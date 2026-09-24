package com.onlinehospital.integration;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * 错误映射：Spring MVC 自己抛的异常必须落到我们那套 {@code Result} 信封上，
 * 而不是掉进 {@code @ExceptionHandler(Exception.class)} 兜底被答成 500。
 *
 * <h2>为什么这一层非测不可</h2>
 *
 * 2026-09-24 走真服务把 41 个端点打了一遍，发现<b>四个不同的调用方错误全都答 500</b>：
 *
 * <pre>
 *   GET  /api/nope/nothing      NoResourceFoundException              → 曾经 500
 *   DELETE /api/drugs           HttpRequestMethodNotSupportedException → 曾经 500
 *   POST /api/auth/login 半截body  HttpMessageNotReadableException     → 曾经 500
 *   GET  /api/schedules 无参数   MissingServletRequestParameterException → 曾经 500
 * </pre>
 *
 * 四条都是同一个成因，所以修的时候是按<b>族</b>修的（接 {@code ServletRequestBindingException}
 * 父类，而不是逐个类接）。这个类盯的就是这个族：将来的第五种绑定失败也必须答 4xx。
 *
 * <p>代价不是那几个请求，而是真正的 500 被淹在里头 —— 路径写错和服务器崩了
 * 在监控上长得一模一样的时候，告警就没人看了。
 *
 * <p>另一条同样重要的断言：**不能**退回 Spring 默认的错误体
 * （{@code {"timestamp":…,"status":…,"error":"Not Found","path":…}}）。前端与网关
 * 解析的是 {@code code/message/data}，换了形状它们只会当成未知响应。
 *
 * <p>闸门在每个子类上重复写一遍：JUnit 的 {@code @EnabledIf} 不被继承，
 * 只写在基类上等于没写（见 {@link DevInfraHttpSupport} 的同名说明）。
 */
@EnabledIf("mysqlReachable")
class ApiErrorMappingHttpTest extends DevInfraHttpSupport {

    private static final String DOCTOR = "doctor1";
    private static final String DOCTOR_PASSWORD = "Doctor@123";

    @Test
    @DisplayName("未知路径 → 404 且是我们的信封，不是 500、也不是 Spring 的默认错误体")
    void unknownPathIsNotFoundNotServerError() throws Exception {
        String token = login(DOCTOR, DOCTOR_PASSWORD);

        MvcResult result = mockMvc.perform(authed(get("/api/nope/nothing"), token)).andReturn();

        assertThat(result.getResponse().getStatus()).isEqualTo(404);
        JsonNode body = assertOurEnvelope(result, 404);
        // 回显请求路径：它是调用方自己发的东西，有指向性，不是内部信息
        assertThat(body.path("message").asText()).contains("/api/nope/nothing");
    }

    @Test
    @DisplayName("路径在但方法不对 → 405（不是 404：把「方法写错」说成「地址写错」会把排查方向带反）")
    void wrongMethodIsMethodNotAllowed() throws Exception {
        String token = login(DOCTOR, DOCTOR_PASSWORD);

        MvcResult result = mockMvc.perform(authed(delete("/api/drugs"), token)).andReturn();

        assertThat(result.getResponse().getStatus()).isEqualTo(405);
        assertOurEnvelope(result, 405);
    }

    @Test
    @DisplayName("请求体不是合法 JSON → 400，且不把 Jackson 的原始消息（类名+偏移量）透出去")
    void unreadableBodyIsBadRequest() throws Exception {
        // 半截 JSON。登录是白名单路径，不需要令牌 —— 这条要验的是解析层，不是鉴权层
        MvcResult result = mockMvc.perform(post("/api/auth/login")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"username\":\"doctor1\",\"password\":")).andReturn();

        assertThat(result.getResponse().getStatus()).isEqualTo(400);
        JsonNode body = assertOurEnvelope(result, 400);
        assertThat(body.path("message").asText())
                .as("Jackson 的原始消息带着内部类名与偏移量，不该出现在响应里")
                .doesNotContain("JSON parse error")
                .doesNotContain("com.onlinehospital");
    }

    @Test
    @DisplayName("缺必填 @RequestParam → 400，且报出缺的是哪个参数")
    void missingRequestParameterIsBadRequest() throws Exception {
        String token = login(DOCTOR, DOCTOR_PASSWORD);

        // departmentId 是必填（from / days 才有默认值）
        MvcResult result = mockMvc.perform(authed(get("/api/schedules"), token)).andReturn();

        assertThat(result.getResponse().getStatus()).isEqualTo(400);
        JsonNode body = assertOurEnvelope(result, 400);
        assertThat(body.path("message").asText())
                .as("「请求参数错误」对着 /api/schedules 的调用方没有任何指向性")
                .contains("departmentId");
    }

    @Test
    @DisplayName("参数类型不对（分页传了字母）→ 400，不是 500")
    void wrongParameterTypeIsBadRequest() throws Exception {
        String token = login(DOCTOR, DOCTOR_PASSWORD);

        MvcResult result = mockMvc.perform(
                authed(get("/api/schedules").param("departmentId", "5").param("days", "abc"), token)).andReturn();

        assertThat(result.getResponse().getStatus()).isEqualTo(400);
        assertOurEnvelope(result, 400);
    }

    @Test
    @DisplayName("不带令牌 → 401；带了令牌但角色不对 → 403。两个必须是不同的码")
    void missingTokenIsUnauthorizedAndWrongRoleIsForbidden() throws Exception {
        MvcResult anonymous = mockMvc.perform(get("/api/drugs")).andReturn();
        assertThat(anonymous.getResponse().getStatus()).isEqualTo(401);
        assertOurEnvelope(anonymous, 401);

        // 死信队列只给管理员。患者令牌是**合法**的，被拒的原因是角色 —— 所以是 403 而不是 401
        String patientToken = freshPatient("role-probe-");
        MvcResult wrongRole = mockMvc.perform(authed(get("/api/dead-letters"), patientToken)).andReturn();
        assertThat(wrongRole.getResponse().getStatus()).isEqualTo(403);
        assertOurEnvelope(wrongRole, 403);
    }

    @Test
    @DisplayName("坏令牌与不带令牌答同一个 401 —— 否则响应差异本身就是令牌有效性探针")
    void aGarbageTokenLooksExactlyLikeNoToken() throws Exception {
        MvcResult none = mockMvc.perform(get("/api/drugs")).andReturn();
        MvcResult garbage = mockMvc.perform(authed(get("/api/drugs"), "not-a-real-jwt")).andReturn();

        assertThat(garbage.getResponse().getStatus()).isEqualTo(none.getResponse().getStatus());
        assertThat(json(garbage).path("code").asInt()).isEqualTo(json(none).path("code").asInt());
        assertThat(json(garbage).path("message").asText()).isEqualTo(json(none).path("message").asText());
    }

    // ------------------------------------------------------------------ helpers

    /**
     * 断言响应体是我们那套信封：{@code code} 与 HTTP 状态一致、{@code message} 非空、
     * {@code data} 为 null，并且**没有** Spring 默认错误体的那些键。
     *
     * @return 解析好的响应体，供调用方继续断言 message
     */
    private JsonNode assertOurEnvelope(MvcResult result, int expectedCode) throws Exception {
        assertThat(result.getResponse().getContentType())
                .as("错误响应也必须是 JSON，否则前端拿到的是一段 HTML")
                .contains(MediaType.APPLICATION_JSON_VALUE);

        JsonNode body = json(result);
        assertThat(body.hasNonNull("code")).as("响应体里没有 code：换了信封形状").isTrue();
        assertThat(body.path("code").asInt()).isEqualTo(expectedCode);
        assertThat(body.path("message").asText()).isNotBlank();
        assertThat(body.path("data").isNull()).isTrue();

        // Spring 默认错误体（BasicErrorController）的指纹。出现任何一个都说明我们的 advice 没接住
        assertThat(body.has("timestamp")).as("这是 Spring 默认错误体，不是我们的 Result").isFalse();
        assertThat(body.has("error")).isFalse();
        assertThat(body.has("path")).isFalse();
        return body;
    }
}
