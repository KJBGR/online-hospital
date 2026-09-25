package com.onlinehospital.integration;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.test.web.servlet.MvcResult;

import java.time.LocalDate;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * 读接口的 HTTP 契约：药品、通知、死信、以及几个列表页。
 *
 * <h2>和 {@link ApiRouteTableTest} 的分工</h2>
 *
 * 路由表证明「这个路径 + 这个动词存在」。这个类证明「拿到的东西是前端要的那个形状」——
 * 路径对、动词对、状态码 200，但 {@code items} 改叫 {@code content}、
 * {@code doseUnit} 改叫 {@code unit} 的话，只有这里会红。
 *
 * <p>这些接口在前端是最容易被忽略的一类（下拉框、红点、后台运维页），
 * 改坏了不会有人立刻报错，只会「这个列表空了」。
 *
 * <p>这个类**只读**，唯一的写操作是「标记通知已读」—— 它是幂等的，且对不存在的 id
 * 也返回成功（理由写在 {@code NotificationController} 上：区分「别人的」与「不存在」
 * 本身就是一条 id 枚举通道）。
 */
@EnabledIf("mysqlReachable")
class ApiReadSurfaceHttpTest extends DevInfraHttpSupport {

    private static final String DOCTOR = "doctor1";
    private static final String DOCTOR_PASSWORD = "Doctor@123";
    private static final String PHARMACIST = "pharmacist";
    private static final String PHARMACIST_PASSWORD = "Pharma@123";
    private static final String ADMIN = "admin";
    private static final String ADMIN_PASSWORD = "Admin@123";

    /** 种子药品：1=阿司匹林肠溶片 2=华法林钠片 */
    private static final long ASPIRIN = 1L;
    private static final long WARFARIN = 2L;

    // ---------------------------------------------------------------- 药品

    @Test
    @DisplayName("药品检索：分页信封是 items/page/size/total/totalPages，不是 Spring 的 Page")
    void drugSearchReturnsOurPageEnvelope() throws Exception {
        String token = login(DOCTOR, DOCTOR_PASSWORD);

        MvcResult result = mockMvc.perform(authed(get("/api/drugs"), token)).andReturn();
        assertThat(result.getResponse().getStatus()).as(body(result)).isEqualTo(200);

        JsonNode page = json(result).path("data");
        // Spring 的 Page 会把 pageable / sort / numberOfElements / first / last 一起序列化出去 ——
        // 那些是仓储层实现细节。对外只承诺这五个字段。
        assertThat(fieldNames(page))
                .containsExactlyInAnyOrder("items", "page", "size", "total", "totalPages");
        assertThat(page.path("items")).isNotEmpty();

        JsonNode drug = page.path("items").get(0);
        assertThat(fieldNames(drug)).contains(
                "id", "code", "name", "genericName", "category", "spec", "maxDailyDose", "doseUnit", "rxOnly");
    }

    @Test
    @DisplayName("按中文名检索能命中 —— 前端药品下拉框走的就是这条路")
    void drugSearchMatchesByChineseName() throws Exception {
        String token = login(DOCTOR, DOCTOR_PASSWORD);

        MvcResult result = mockMvc.perform(
                authed(get("/api/drugs").param("keyword", "阿司匹林"), token)).andReturn();
        assertThat(result.getResponse().getStatus()).as(body(result)).isEqualTo(200);

        JsonNode items = json(result).path("data").path("items");
        assertThat(items).as("按中文名搜不到药，下拉框就等于空的").isNotEmpty();
        assertThat(items.get(0).path("name").asText()).contains("阿司匹林");

        // 说清这条**没有**验到什么：MockMvc 的 param() 直接把字符串塞进请求对象，
        // 不走查询串的百分号解码，所以这一条不是「URI 编码」的测试。
        // 中文查询串在真实网络上的编解码由容器配置决定（server.tomcat.uri-encoding）。
    }

    @Test
    @DisplayName("单药相互作用：直接边与传导路径分开返回，且 depth=1 的就是直接边")
    void singleDrugInteractionsSeparateDirectEdgesFromTransitivePaths() throws Exception {
        String token = login(DOCTOR, DOCTOR_PASSWORD);

        MvcResult result = mockMvc.perform(
                authed(get("/api/drugs/" + ASPIRIN + "/interactions"), token)).andReturn();
        assertThat(result.getResponse().getStatus()).as(body(result)).isEqualTo(200);

        JsonNode graph = json(result).path("data");
        assertThat(fieldNames(graph)).contains("nodes", "directEdges", "transitivePaths");
        assertThat(fieldNames(graph.path("directEdges").get(0)))
                .as("边的字段名就是前端画图用的那些")
                .contains("fromDrugId", "toDrugId", "severity", "mechanism", "description",
                        "requiresAction", "depth");

        // 种子里的 MAJOR 边：阿司匹林 → 华法林
        JsonNode major = null;
        for (JsonNode edge : graph.path("directEdges")) {
            if (edge.path("toDrugId").asLong() == WARFARIN) {
                major = edge;
            }
        }
        assertThat(major).as("种子里 ASP→WARF 是 MAJOR 边，直接边里必须有它").isNotNull();
        assertThat(major.path("severity").asText()).isEqualTo("MAJOR");
        assertThat(major.path("depth").asInt()).isEqualTo(1);
        assertThat(major.path("requiresAction").asBoolean()).isTrue();
        assertThat(major.path("description").asText()).isNotBlank();
    }

    @Test
    @DisplayName("处方级相互作用图是 POST + JSON 数组（不是 GET + 逗号串，那样药一多就 414）")
    void prescriptionLevelGraphTakesAPostedIdList() throws Exception {
        String token = login(DOCTOR, DOCTOR_PASSWORD);

        MvcResult result = mockMvc.perform(authed(jsonPost("/api/drugs/interaction-graph", """
                {"drugIds":[%d,%d],"maxDepth":2}
                """.formatted(ASPIRIN, WARFARIN)), token)).andReturn();
        assertThat(result.getResponse().getStatus()).as(body(result)).isEqualTo(200);

        JsonNode graph = json(result).path("data");
        // 断言「这两味药都在图里」，而不是「nodes 恰好 2 个」：nodes 是从边集反推出来的，
        // 将来图上加了药、或 maxDepth 让某味药多牵出几个邻居，都不是缺陷，
        // 而 hasSize(2) 会把它们全判成红灯 —— 测的是实现细节而不是契约。
        Set<Long> nodeIds = new LinkedHashSet<>();
        graph.path("nodes").forEach(n -> nodeIds.add(n.path("drugId").asLong()));
        assertThat(nodeIds).as("处方里这两味药必须出现在图里").contains(ASPIRIN, WARFARIN);
        assertThat(graph.path("directEdges")).as("这两味药在种子里就有 MAJOR 边").isNotEmpty();
    }

    // ---------------------------------------------------------------- 通知

    @Test
    @DisplayName("通知：列表是分页信封，未读数是包了一层的对象，标记已读对不存在的 id 也成功")
    void notificationsListCountAndIdempotentRead() throws Exception {
        // 全新患者：收件箱是空的，这样「列表形状」不会与「有没有数据」混在一起判断
        String patientToken = freshPatient("notify-");

        MvcResult list = mockMvc.perform(authed(get("/api/notifications"), patientToken)).andReturn();
        assertThat(list.getResponse().getStatus()).as(body(list)).isEqualTo(200);
        JsonNode page = json(list).path("data");
        assertThat(fieldNames(page))
                .containsExactlyInAnyOrder("items", "page", "size", "total", "totalPages");
        assertThat(page.path("items")).isEmpty();

        MvcResult count = mockMvc.perform(
                authed(get("/api/notifications/unread-count"), patientToken)).andReturn();
        assertThat(count.getResponse().getStatus()).as(body(count)).isEqualTo(200);
        // 包一层对象而不是裸数字：裸数字将来加不了字段
        assertThat(json(count).path("data").path("count").asLong()).isZero();

        // 幂等 + 防枚举：点别人的、点不存在的，一律成功。
        // 答 404/403 会确认「这个 id 存在」——那就是一条 id 枚举通道。
        MvcResult markRead = mockMvc.perform(
                authed(post("/api/notifications/999999999/read"), patientToken)).andReturn();
        assertThat(markRead.getResponse().getStatus())
                .as("标记不存在的通知必须成功（幂等语义），答 404 会把「存在与否」透出去：%s", body(markRead))
                .isEqualTo(200);
        assertThat(json(markRead).path("code").asInt()).isZero();
    }

    // ---------------------------------------------------------------- 死信队列

    @Test
    @DisplayName("死信：列表 / 计数三态 / 非法状态值答 400 而不是 500")
    void deadLettersListCountsAndInvalidStatus() throws Exception {
        String adminToken = login(ADMIN, ADMIN_PASSWORD);

        MvcResult list = mockMvc.perform(authed(get("/api/dead-letters"), adminToken)).andReturn();
        assertThat(list.getResponse().getStatus()).as(body(list)).isEqualTo(200);
        assertThat(fieldNames(json(list).path("data")))
                .containsExactlyInAnyOrder("items", "page", "size", "total", "totalPages");

        MvcResult counts = mockMvc.perform(authed(get("/api/dead-letters/counts"), adminToken)).andReturn();
        assertThat(counts.getResponse().getStatus()).as(body(counts)).isEqualTo(200);
        // 三个状态各一个字段，包一层对象而不是 Map —— Map 的 key 是枚举，序列化形状不稳定
        assertThat(fieldNames(json(counts).path("data")))
                .containsExactlyInAnyOrder("pending", "replayed", "discarded");

        // 枚举值写错：这是「调用方传错值」，必须落在 400，不能掉进兜底变成 500 ——
        // 于是一次筛选条件打错在监控里长得跟服务故障一模一样
        MvcResult bogus = mockMvc.perform(
                authed(get("/api/dead-letters").param("status", "NOT_A_STATUS"), adminToken)).andReturn();
        assertThat(bogus.getResponse().getStatus()).as(body(bogus)).isEqualTo(400);
        assertThat(json(bogus).path("code").asInt()).isEqualTo(400);
        // 回显调用方自己传的值：它是请求里的东西，不是我们的内部信息
        assertThat(json(bogus).path("message").asText()).contains("NOT_A_STATUS");
    }

    // ---------------------------------------------------------------- 列表页与取消

    @Test
    @DisplayName("四个列表页各自的可见性范围：我的挂号 / 我的问诊 / 医生队列 / 药师待审")
    void theFourListEndpointsAnswerForTheirOwnRole() throws Exception {
        String patientToken = freshPatient("lists-");

        for (String path : new String[]{"/api/appointments/mine", "/api/consultations/mine"}) {
            MvcResult result = mockMvc.perform(authed(get(path), patientToken)).andReturn();
            assertThat(result.getResponse().getStatus()).as("%s → %s", path, body(result)).isEqualTo(200);
            assertThat(json(result).path("data").isArray()).as("%s 应当返回数组", path).isTrue();
        }

        MvcResult queue = mockMvc.perform(authed(get("/api/consultations/doctor-queue"),
                login(DOCTOR, DOCTOR_PASSWORD))).andReturn();
        assertThat(queue.getResponse().getStatus()).as(body(queue)).isEqualTo(200);
        assertThat(json(queue).path("data").isArray()).isTrue();

        MvcResult pending = mockMvc.perform(authed(get("/api/prescriptions/pending"),
                login(PHARMACIST, PHARMACIST_PASSWORD))).andReturn();
        assertThat(pending.getResponse().getStatus()).as(body(pending)).isEqualTo(200);
        assertThat(json(pending).path("data").isArray()).isTrue();

        // 患者看药师队列 → 403。这一条与上面三条一起说明「列表不是公开的」
        MvcResult forbidden = mockMvc.perform(
                authed(get("/api/prescriptions/pending"), patientToken)).andReturn();
        assertThat(forbidden.getResponse().getStatus()).isEqualTo(403);
    }

    @Test
    @DisplayName("未付款的挂号可以取消，取消后状态是 CANCELLED 且号源还回去了")
    void anUnpaidAppointmentCanBeCancelled() throws Exception {
        String patientToken = freshPatient("cancel-");
        String adminToken = login(ADMIN, ADMIN_PASSWORD);
        long scheduleId = publishSlot(adminToken).id();

        MvcResult booked = mockMvc.perform(authed(
                jsonPost("/api/appointments", "{\"scheduleId\":%d}".formatted(scheduleId)), patientToken)
                .header("Idempotency-Key", UUID.randomUUID().toString())).andReturn();
        assertThat(booked.getResponse().getStatus()).as(body(booked)).isEqualTo(200);
        long appointmentId = json(booked).path("data").path("id").asLong();
        int beforeCancel = remainingSlots(scheduleId);

        MvcResult cancelled = mockMvc.perform(
                authed(post("/api/appointments/" + appointmentId + "/cancel"), patientToken)).andReturn();
        assertThat(cancelled.getResponse().getStatus()).as(body(cancelled)).isEqualTo(200);
        assertThat(json(cancelled).path("data").path("status").asText()).isEqualTo("CANCELLED");

        // 号源要还回去，否则取消几次这个号源就永久消失了
        assertThat(remainingSlots(scheduleId))
                .as("取消后号源没有归还：一次取消永久吃掉一个号")
                .isEqualTo(beforeCancel + 1);
    }

    @Test
    @DisplayName("号源列表按科室 + 日期查，详情是同一份视图，不存在的 id 答 404 而不是 500")
    void scheduleListAndDetailCarryTheBookingPageFields() throws Exception {
        String patientToken = freshPatient("sched-");
        ScheduleSlot published = publishSlot(login(ADMIN, ADMIN_PASSWORD));

        MvcResult list = mockMvc.perform(authed(get("/api/schedules")
                .param("departmentId", "5")
                .param("from", published.workDate().toString())
                .param("days", "1"), patientToken)).andReturn();
        assertThat(list.getResponse().getStatus()).as(body(list)).isEqualTo(200);

        JsonNode items = json(list).path("data");
        // 这一路是**裸数组**，不是药品/通知那种分页信封 —— 取号页按天渲染，没有第二页
        assertThat(items.isArray()).as("号源列表应当是数组：%s", body(list)).isTrue();

        JsonNode mine = null;
        for (JsonNode candidate : items) {
            if (candidate.path("id").asLong() == published.id()) {
                mine = candidate;
            }
        }
        assertThat(mine).as("刚发布的号源没出现在 %s 这一天的列表里", published.workDate()).isNotNull();
        assertThat(fieldNames(mine)).containsExactlyInAnyOrder(
                "id", "doctorId", "departmentId", "workDate", "period",
                "totalSlots", "remainingSlots", "status");
        assertThat(mine.path("doctorId").asLong()).isEqualTo(9);
        assertThat(mine.path("departmentId").asLong()).isEqualTo(5);
        assertThat(mine.path("period").asText()).isEqualTo("AM");
        assertThat(mine.path("workDate").asText()).isEqualTo(published.workDate().toString());

        MvcResult detail = mockMvc.perform(
                authed(get("/api/schedules/" + published.id()), patientToken)).andReturn();
        assertThat(detail.getResponse().getStatus()).as(body(detail)).isEqualTo(200);
        JsonNode one = json(detail).path("data");
        assertThat(one.path("id").asLong()).isEqualTo(published.id());
        assertThat(fieldNames(one)).containsExactlyInAnyOrder(
                "id", "doctorId", "departmentId", "workDate", "period",
                "totalSlots", "remainingSlots", "status");

        // 取不到号源原本会掉进兜底变 500 —— 那是「服务故障」，而它只是「这个 id 没有」。
        // 前端要靠 404 才能把这行列表项安静地去掉，而不是弹一个红色报错。
        MvcResult missing = mockMvc.perform(authed(get("/api/schedules/999999999"), patientToken)).andReturn();
        assertThat(missing.getResponse().getStatus()).as(body(missing)).isEqualTo(404);
    }

    @Test
    @DisplayName("药品详情：单条视图的字段名与列表项一致，不存在的 id 答 404")
    void drugDetailMatchesTheListShape() throws Exception {
        String token = login(DOCTOR, DOCTOR_PASSWORD);

        MvcResult detail = mockMvc.perform(authed(get("/api/drugs/" + ASPIRIN), token)).andReturn();
        assertThat(detail.getResponse().getStatus()).as(body(detail)).isEqualTo(200);
        JsonNode drug = json(detail).path("data");
        assertThat(drug.path("id").asLong()).isEqualTo(ASPIRIN);
        assertThat(drug.path("name").asText()).isNotBlank();
        // 详情与列表项必须是同一个形状：前端两个页面读同一组字段，分叉了只有一个页面会坏
        assertThat(fieldNames(drug)).contains(
                "id", "code", "name", "genericName", "category", "spec", "maxDailyDose", "doseUnit", "rxOnly");

        MvcResult missing = mockMvc.perform(authed(get("/api/drugs/999999999"), token)).andReturn();
        assertThat(missing.getResponse().getStatus()).as(body(missing)).isEqualTo(404);
    }

    // ---------------------------------------------------------------- 科室

    @Test
    @DisplayName("科室列表：裸数组 + id/code/name，且接口给的 id 就是排班接口要的那个 id")
    void departmentIdsFromTheApiAreTheOnesTheScheduleApiWants() throws Exception {
        String token = freshPatient("dept-");

        MvcResult result = mockMvc.perform(authed(get("/api/departments"), token)).andReturn();
        assertThat(result.getResponse().getStatus()).as(body(result)).isEqualTo(200);

        JsonNode items = json(result).path("data");
        // 与号源列表同样是**裸数组**：科室就那么几个，没有第二页
        assertThat(items.isArray()).as("科室列表应当是数组：%s", body(result)).isTrue();
        // 不断言具体条数：种子里的科室是参考数据，将来加了科室不该让这条红
        assertThat(items).as("V3 种子里就有科室，一条都读不到说明种子没跑").isNotEmpty();

        JsonNode cardio = null;
        for (JsonNode item : items) {
            // 三个字段就是前端下拉框读的那些。多给一个恒为 true 的 enabled 字段没有意义
            assertThat(fieldNames(item)).containsExactlyInAnyOrder("id", "code", "name");
            assertThat(item.path("name").asText()).isNotBlank();
            if ("CARDIO".equals(item.path("code").asText())) {
                cardio = item;
            }
        }
        assertThat(cardio).as("V3 种子里有 CARDIO 心血管内科").isNotNull();

        // ⚠️ 这条用例存在的全部理由：**科室 id 必须从接口拿，不能写死**。
        // V3 的 `INSERT INTO department (code, name, enabled)` 不含 id，id 由自增分配，
        // 配 `ON DUPLICATE KEY UPDATE` —— 所以同一个 code 在不同库里 id 可以不同。
        // 下面刻意不写 "CARDIO 的 id 是 1"，而是拿接口给的 id 走完「发布号源 → 按该 id 查回来」，
        // 这正是前端「选科室 → 看号」那一步。写死 id 的代码换一个库会静默指向别的科室。
        long cardioId = cardio.path("id").asLong();
        long cardioDoctorId = jdbcTemplate.queryForObject(
                "SELECT user_id FROM doctor_profile WHERE department_id = ?", Long.class, cardioId);

        ScheduleSlot published = publishSlot(login(ADMIN, ADMIN_PASSWORD), cardioDoctorId, cardioId);

        MvcResult list = mockMvc.perform(authed(get("/api/schedules")
                .param("departmentId", String.valueOf(cardioId))
                .param("from", published.workDate().toString())
                .param("days", "1"), token)).andReturn();
        assertThat(list.getResponse().getStatus()).as(body(list)).isEqualTo(200);

        boolean found = false;
        for (JsonNode row : json(list).path("data")) {
            if (row.path("id").asLong() == published.id()) {
                found = true;
                assertThat(row.path("departmentId").asLong())
                        .as("接口给的科室 id 与号源上的 departmentId 必须是同一套编号")
                        .isEqualTo(cardioId);
            }
        }
        assertThat(found).as("用接口给的科室 id 发布、再用同一个 id 查，号源必须查得到").isTrue();
    }

    @Test
    @DisplayName("科室列表要登录 —— 它不是公开数据")
    void departmentsRequireAuthentication() throws Exception {
        // @RequireRole 空参数 = 「已登录即可，不限角色」。空参数**不等于**公开：
        // 这条断言就是钉住这一点，免得哪天有人把空参数读成「谁都能看」
        MvcResult anonymous = mockMvc.perform(get("/api/departments")).andReturn();
        assertThat(anonymous.getResponse().getStatus()).as(body(anonymous)).isEqualTo(401);
    }

    // ---------------------------------------------------------------- helpers

    /** 发布出去的一个号源。带上日期是因为号源列表按日期查，光有 id 定位不到它。 */
    private record ScheduleSlot(long id, LocalDate workDate) {
    }

    /** 发布一个排班。日期按用例随机撒到十年后，见链路测试里的同类说明。 */
    private ScheduleSlot publishSlot(String adminToken) throws Exception {
        return publishSlot(adminToken, 9, 5);
    }

    /** 指定医生与科室的版本：科室 id 由调用方从接口拿，不写死。 */
    private ScheduleSlot publishSlot(String adminToken, long doctorId, long departmentId) throws Exception {
        LocalDate workDate = LocalDate.of(2031, 1, 1)
                .plusDays(ThreadLocalRandom.current().nextInt(3650));

        MvcResult result = mockMvc.perform(authed(jsonPost("/api/schedules", """
                {"doctorId":%d,"departmentId":%d,"workDate":"%s","period":"AM","totalSlots":50}
                """.formatted(doctorId, departmentId, workDate)), adminToken)).andReturn();
        assertThat(result.getResponse().getStatus()).as("发布排班失败：%s", body(result)).isEqualTo(200);
        return new ScheduleSlot(json(result).path("data").path("id").asLong(), workDate);
    }

    /** 直接读库里的余量，而不是调接口 —— 要验的正是「接口做完事之后，库里对不对」。 */
    private int remainingSlots(long scheduleId) {
        Integer remaining = jdbcTemplate.queryForObject(
                "SELECT remaining_slots FROM schedule WHERE id = ?", Integer.class, scheduleId);
        assertThat(remaining).isNotNull();
        return remaining;
    }

    /**
     * 一个 JSON 对象**恰好**有哪些字段。
     * <p>
     * 用集合比而不是逐字段 {@code has("a","b")}：这些断言想抓的是**增字段**（内部实现细节漏到对外契约上），
     * 逐字段断言对「多了一个 {@code pageable}」完全无感，而 {@code containsExactlyInAnyOrder} 会红。
     * <p>
     * 对象才有字段名；数组/标量走这里会拿到空集，于是断言失败 —— 这是想要的行为（形状本来就不对）。
     */
    private static Set<String> fieldNames(JsonNode node) {
        Set<String> names = new LinkedHashSet<>();
        node.fieldNames().forEachRemaining(names::add);
        return names;
    }
}
