package com.onlinehospital.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 鉴权链路的 HTTP 层验证：filter 解析令牌 → 切面判定准入 → 控制器 → 异常映射，
 * 四段必须在一条真实请求里串起来才有意义。
 *
 * 用 MockMvc 而不是起真端口，是因为这一层要验的是「拦截与映射」，
 * 而不是网络栈；MockMvc 默认会把容器里注册的 Filter Bean 挂上，
 * 所以 AuthFilter 是真跑的（这一点不成立的话下面几条会一起红，不会静默变绿）。
 */
@SpringBootTest
@AutoConfigureMockMvc
@EnabledIf("mysqlReachable")
class AuthHttpIntegrationTest {

    private static final String MYSQL_HOST = env("MYSQL_HOST", "localhost");
    private static final String MYSQL_PORT = env("MYSQL_PORT", "13306");
    private static final String MYSQL_DB = env("MYSQL_DATABASE", "online_hospital");

    private static final AtomicLong SEQ = new AtomicLong(System.nanoTime() % 10_000_000L);

    @DynamicPropertySource
    static void pointAtTheDevInfra(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> "jdbc:mysql://%s:%s/%s".formatted(MYSQL_HOST, MYSQL_PORT, MYSQL_DB)
                + "?useUnicode=true&characterEncoding=UTF-8&serverTimezone=Asia/Shanghai"
                + "&allowPublicKeyRetrieval=true&useSSL=false");
        registry.add("spring.datasource.username", () -> env("MYSQL_USER", "root"));
        registry.add("spring.datasource.password", () -> env("MYSQL_PASSWORD", "root123"));
        registry.add("spring.data.redis.port", () -> env("REDIS_PORT", "16379"));
        registry.add("xxl.job.enabled", () -> "false");
    }

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private ObjectMapper objectMapper;
    @Autowired
    private JdbcTemplate jdbcTemplate;

    private final List<String> createdUsernames = new ArrayList<>();

    @AfterEach
    void cleanUp() {
        for (String username : createdUsernames) {
            jdbcTemplate.update("DELETE FROM sys_user WHERE username = ?", username);
        }
        createdUsernames.clear();
    }

    @Test
    @DisplayName("种子医生能登进来，且响应里带着科室与职称")
    void seededDoctorCanLogInAndGetsDepartmentAndTitle() throws Exception {
        mockMvc.perform(login("doctor1", "Doctor@123"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.token").isNotEmpty())
                .andExpect(jsonPath("$.data.expiresInSeconds").isNumber())
                .andExpect(jsonPath("$.data.profile.username").value("doctor1"))
                .andExpect(jsonPath("$.data.profile.role").value("DOCTOR"))
                .andExpect(jsonPath("$.data.profile.title").value("CHIEF"))
                .andExpect(jsonPath("$.data.profile.departmentId").isNumber());
    }

    @Test
    @DisplayName("口令哈希绝不能出现在响应里")
    void thePasswordHashNeverLeavesTheServer() throws Exception {
        MvcResult result = mockMvc.perform(login("doctor1", "Doctor@123")).andReturn();

        String raw = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(raw).doesNotContain("pbkdf2").doesNotContain("passwordHash").doesNotContain("password_hash");
    }

    @Test
    @DisplayName("账号不存在与口令不对返回完全一样的响应 —— 否则响应体本身就是用户名枚举器")
    void unknownUserAndWrongPasswordAreIndistinguishable() throws Exception {
        MvcResult wrongPassword = mockMvc.perform(login("doctor1", "DefinitelyNotThePassword")).andReturn();
        MvcResult unknownUser = mockMvc.perform(login("no-such-user-" + SEQ.incrementAndGet(), "Whatever@123")).andReturn();

        assertThat(wrongPassword.getResponse().getStatus()).isEqualTo(401);
        assertThat(unknownUser.getResponse().getStatus()).isEqualTo(401);

        JsonNode a = json(wrongPassword);
        JsonNode b = json(unknownUser);
        assertThat(a.path("code").asInt()).isEqualTo(b.path("code").asInt());
        assertThat(a.path("message").asText()).isEqualTo(b.path("message").asText());
        assertThat(a.path("message").asText()).doesNotContain("不存在").doesNotContain("口令不匹配");
    }

    @Test
    @DisplayName("被停用的账号拿着正确口令也进不来，且给出的是同一个通用错误")
    void disabledAccountCannotLogIn() throws Exception {
        String username = "disabled-" + SEQ.incrementAndGet();
        register(username, "Passw0rd!", "停用测试", phone());
        jdbcTemplate.update("UPDATE sys_user SET status = 'DISABLED' WHERE username = ?", username);

        MvcResult result = mockMvc.perform(login(username, "Passw0rd!")).andReturn();
        assertThat(result.getResponse().getStatus()).isEqualTo(401);

        // 与「口令不对」同一个响应：不告诉调用方这个账号存在过
        MvcResult wrongPassword = mockMvc.perform(login("doctor1", "DefinitelyNotThePassword")).andReturn();
        assertThat(json(result).path("message").asText())
                .isEqualTo(json(wrongPassword).path("message").asText());
    }

    @Test
    @DisplayName("不带令牌访问 /me → 401")
    void meWithoutTokenIsUnauthorized() throws Exception {
        mockMvc.perform(get("/api/auth/me")).andExpect(status().isUnauthorized());
    }

    @Test
    @DisplayName("带令牌访问 /me 能拿回身份 —— 这条是 AuthFilter 白名单的回归测试")
    void meWithTokenReturnsTheSameIdentity() throws Exception {
        String token = tokenOf(mockMvc.perform(login("doctor2", "Doctor@123"))
                .andExpect(status().isOk()).andReturn());

        // 回归点：/api/auth/me 曾经落在 AuthFilter 跳过的 "/api/auth/" 前缀里，
        // 令牌从来没被解析过，于是**带着合法令牌也是 401**。
        // 白名单改成精确路径之后这条才可能通过。写成「断言 token 非空」是抓不到的。
        mockMvc.perform(get("/api/auth/me").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.username").value("doctor2"))
                .andExpect(jsonPath("$.data.role").value("DOCTOR"))
                .andExpect(jsonPath("$.data.departmentId").isNumber())
                // /me 不该再签发一个 token
                .andExpect(jsonPath("$.data.token").doesNotExist());
    }

    @Test
    @DisplayName("注册时请求体里塞 role=ADMIN 也没用，落库就是 PATIENT")
    void registrationCannotEscalateItsOwnRole() throws Exception {
        String username = "escalate-" + SEQ.incrementAndGet();
        // 关键：请求体里显式带一个 role。Jackson 默认忽略未知字段，所以它会被**静默丢弃** ——
        // 这正是我们要的：不报错、也不生效。若哪天有人「顺手」把这个字段读进来，这条就红。
        String body = """
                {"username":"%s","password":"Passw0rd!","realName":"提权测试","phone":"%s","role":"ADMIN"}
                """.formatted(username, phone());

        mockMvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.profile.role").value("PATIENT"));
        createdUsernames.add(username);

        String persistedRole = jdbcTemplate.queryForObject(
                "SELECT role FROM sys_user WHERE username = ?", String.class, username);
        assertThat(persistedRole).as("请求体里的 role 起效了，这是一条提权路径").isEqualTo("PATIENT");
    }

    @Test
    @DisplayName("参数校验真的在跑：短口令被拒在 400，而不是静默入库")
    void validationActuallyFires() throws Exception {
        String body = """
                {"username":"shortpw-%d","password":"123","realName":"测试","phone":"%s"}
                """.formatted(SEQ.incrementAndGet(), phone());

        mockMvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("口令长度")));
    }

    @Test
    @DisplayName("手机号格式不对也是 400")
    void malformedPhoneIsRejected() throws Exception {
        String body = """
                {"username":"badphone-%d","password":"Passw0rd!","realName":"测试","phone":"12345"}
                """.formatted(SEQ.incrementAndGet());

        mockMvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("手机号格式")));
    }

    @Test
    @DisplayName("用户名重复 → 409，不是 500")
    void duplicateUsernameIsAConflict() throws Exception {
        String username = "dupe-" + SEQ.incrementAndGet();
        register(username, "Passw0rd!", "重名测试", phone());

        String body = """
                {"username":"%s","password":"Passw0rd!","realName":"重名测试","phone":"%s"}
                """.formatted(username, phone());

        mockMvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(409));
    }

    // ---------------------------------------------------------------- helpers

    private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder login(String username,
                                                                                            String password) {
        return post("/api/auth/login")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"username":"%s","password":"%s"}
                        """.formatted(username, password));
    }

    private void register(String username, String password, String realName, String phone) throws Exception {
        String body = """
                {"username":"%s","password":"%s","realName":"%s","phone":"%s"}
                """.formatted(username, password, realName, phone);
        mockMvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk());
        createdUsernames.add(username);
    }

    private String tokenOf(MvcResult result) throws Exception {
        return json(result).path("data").path("token").asText();
    }

    private JsonNode json(MvcResult result) throws Exception {
        return objectMapper.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    /** 每次调用给一个不同的合法手机号，避免跨用例撞唯一键。 */
    private static String phone() {
        return "139" + String.format("%08d", SEQ.incrementAndGet() % 100_000_000L);
    }

    @SuppressWarnings("unused")
    static boolean mysqlReachable() {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(MYSQL_HOST, Integer.parseInt(MYSQL_PORT)), 500);
            return true;
        } catch (Exception ex) {
            return false;
        }
    }

    private static String env(String key, String fallback) {
        String value = System.getenv(key);
        return value == null || value.isBlank() ? fallback : value;
    }
}
