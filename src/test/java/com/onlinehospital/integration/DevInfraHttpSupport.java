package com.onlinehospital.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * 走 HTTP 的集成测试共用底座：真 MySQL + 真 Redis + MockMvc（容器里注册的 Filter 会挂上，
 * 所以 AuthFilter 是真跑的）。
 *
 * <h2>为什么要有这个类</h2>
 *
 * 在它之前 {@code AuthHttpIntegrationTest} 是**唯一**走 HTTP 的测试，其余 8 个控制器
 * 都只被直接调 service 验过。后果不是理论上的：2026-09-24 起真服务跑一遍闭环，
 * 挖出五个只在「路由 + 参数绑定 + 序列化」这一层才存在的缺陷，其中最重的一个是
 * <b>开方接口恒定 500</b>（占位处方号 44 字符撞 VARCHAR(32)，而 {@code issue()} 零覆盖）。
 * 路径写错、DTO 字段改名、注解写错这类问题，Service 层测试**原理上**测不出来。
 *
 * <h2>限流桶必须在每个用例前清掉</h2>
 *
 * 令牌桶是 Redis 里的**跨进程共享状态**（真服务、{@code TokenBucketRateLimiterRedisTest}
 * 与本套件用的是同一个 Redis）。{@code auth:login} 的额度是「突发 10、之后每秒 1」且按 IP 计，
 * 而 MockMvc 的请求全都来自同一个 remoteAddr。不清桶，这个套件就会从「第 N 次登录」开始
 * 随机 429，而且**跑得越多越容易红** —— 一个自己会随时间恶化的测试。
 *
 * <h2>闸门要写在每个子类上</h2>
 *
 * {@code @EnabledIf} **不是 {@code @Inherited} 的**（JUnit 自己的 javadoc 写着这句，
 * 实现里也是看容器注解有没有 {@code @Inherited} 来决定要不要往父类走）。
 * 只写在下面这一行等于没写：子类会在没有 MySQL 的环境里照常跑，然后一整片红 ——
 * 包括 CI。所以每个具体测试类都要自己写一遍 {@code @EnabledIf("mysqlReachable")}，
 * 方法体从本类继承即可。
 */
@SpringBootTest
@AutoConfigureMockMvc
@EnabledIf("mysqlReachable")
abstract class DevInfraHttpSupport {

    static final String MYSQL_HOST = env("MYSQL_HOST", "localhost");
    static final String MYSQL_PORT = env("MYSQL_PORT", "13306");
    private static final String MYSQL_DB = env("MYSQL_DATABASE", "online_hospital");

    /** 跨用例造唯一用户名 / 手机号。取 nanoTime 而不是小计数器：类之间不共享静态量。 */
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
    protected MockMvc mockMvc;
    @Autowired
    protected ObjectMapper objectMapper;
    @Autowired
    protected JdbcTemplate jdbcTemplate;
    @Autowired
    protected StringRedisTemplate redis;

    private final List<String> createdUsernames = new ArrayList<>();

    @BeforeEach
    void clearRateLimitBuckets() {
        Set<String> keys = redis.keys("oh:rl:bucket:*");
        if (keys != null && !keys.isEmpty()) {
            redis.delete(keys);
        }
    }

    @AfterEach
    void removeCreatedUsers() {
        for (String username : createdUsernames) {
            jdbcTemplate.update("DELETE FROM sys_user WHERE username = ?", username);
        }
        createdUsernames.clear();
    }

    // ------------------------------------------------------------------ HTTP helpers

    protected MockHttpServletRequestBuilder authed(MockHttpServletRequestBuilder builder, String token) {
        return builder.header("Authorization", "Bearer " + token);
    }

    protected MockHttpServletRequestBuilder jsonPost(String path, String body) {
        return post(path).contentType(MediaType.APPLICATION_JSON).content(body);
    }

    /** 登录并返回 token。种子口令见 V3 迁移头部（admin=Admin@123 / doctor*=Doctor@123 等）。 */
    protected String login(String username, String password) throws Exception {
        return loginData(username, password).path("token").asText();
    }

    /**
     * 登录并返回整份 {@code data}（含 {@code token} 与 {@code profile}）。
     *
     * <p>要种子账号的 <b>id</b> 时用这个，别写死字面量 —— 见
     * {@link com.onlinehospital.integration.PrescriptionHttpChainIntegrationTest} 顶部那段：
     * V3 迁移的账号 {@code INSERT} 不含 id（自增），所以它们的 id 取决于这个库的历史，
     * 而不取决于迁移内容。2026-09-24 CI 第一次跑就因此红了 5 例：
     * 写测试那台机器的库漂到了 doctor1=9 / CARDIO=5，而纯按迁移建出来的库是 2 / 1。
     */
    protected JsonNode loginData(String username, String password) throws Exception {
        MvcResult result = mockMvc.perform(jsonPost("/api/auth/login", """
                {"username":"%s","password":"%s"}
                """.formatted(username, password))).andReturn();
        return json(result).path("data");
    }

    /** 注册一个全新患者并返回它的 token。用例之间不共享患者，免得撞 V5 的占号唯一键。 */
    protected String freshPatient(String usernamePrefix) throws Exception {
        String username = usernamePrefix + SEQ.incrementAndGet();
        MvcResult result = mockMvc.perform(jsonPost("/api/auth/register", """
                {"username":"%s","password":"Passw0rd!","realName":"接口测试","phone":"%s"}
                """.formatted(username, freshPhone()))).andReturn();
        createdUsernames.add(username);
        return json(result).path("data").path("token").asText();
    }

    protected JsonNode json(MvcResult result) throws Exception {
        return objectMapper.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    protected String body(MvcResult result) throws Exception {
        return result.getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    protected static String freshPhone() {
        return "139" + String.format("%08d", SEQ.incrementAndGet() % 100_000_000L);
    }

    // ------------------------------------------------------------------ 闸门

    @SuppressWarnings("unused")
    static boolean mysqlReachable() {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(MYSQL_HOST, Integer.parseInt(MYSQL_PORT)), 500);
            return true;
        } catch (Exception ex) {
            return false;
        }
    }

    protected static String env(String key, String fallback) {
        String value = System.getenv(key);
        return value == null || value.isBlank() ? fallback : value;
    }
}
