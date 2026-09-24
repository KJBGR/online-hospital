package com.onlinehospital.integration;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.test.web.servlet.MvcResult;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * 处方闭环走 HTTP：挂号 → 付款 → 发起问诊 → 医生接诊 → 双方对话 → 开方 → 审方 → 发药。
 *
 * <h2>这条链路为什么非走 HTTP 不可</h2>
 *
 * 2026-09-24 第一次把真服务起起来、拿令牌把这条路打了一遍，挖出两个**只在这一层存在**的缺陷：
 *
 * <ul>
 *   <li><b>开方恒定 500。</b>占位处方号是 {@code "PENDING-" + UUID.randomUUID()} = 44 字符，
 *       而 {@code prescription_no} 是 {@code VARCHAR(32)} —— 每一条开方都撞
 *       {@code Data too long for column}。开方这个功能<b>从来没有成功过一次</b>。
 *       它躲过所有测试的原因是 {@code issue()} 零覆盖，而零覆盖的原因是
 *       没有一条测试把这条链真正串起来过。</li>
 *   <li><b>创建类响应里 {@code createdAt} 恒为 null。</b>17 个实体的时间列写着
 *       {@code insertable = false} 却没配 {@code @Generated}，Hibernate 插入后不回读 ——
 *       于是「创建返回的对象」与「随后 GET 到的对象」不是同一个东西。</li>
 * </ul>
 *
 * <p>两个都不报错、都是 200，测试层全绿。只有「起服务 + 拿令牌 + 按真实顺序打一遍」才看得见。
 * 这个类就是那条路径的可重复版本。
 *
 * <p>顺带把 DTO 的字段名也钉住的 —— 前端读的是 {@code data.items[].drugId} 这种字面量，
 * 改个名字编译器不会说话。
 *
 * <p>闸门重复写的原因见 {@link DevInfraHttpSupport}：{@code @EnabledIf} 不被继承。
 */
@EnabledIf("mysqlReachable")
class PrescriptionHttpChainIntegrationTest extends DevInfraHttpSupport {

    private static final String DOCTOR = "doctor1";
    private static final String DOCTOR_PASSWORD = "Doctor@123";
    private static final String PHARMACIST = "pharmacist";
    private static final String PHARMACIST_PASSWORD = "Pharma@123";
    private static final String ADMIN = "admin";
    private static final String ADMIN_PASSWORD = "Admin@123";

    /**
     * doctor1 的真实 user id 与它所属科室的 id —— <b>从登录响应里取，不写死</b>。
     *
     * <p>这里原先写着 {@code DOCTOR1_ID = 9L} / {@code DEPARTMENT_ID = 5L}，在写它的那台机器上
     * 一直是对的，换一个库就错。根因是 V3 迁移的账号 {@code INSERT} <b>不含 id</b>（自增）：
     * 这些 id 取决于库的历史，不取决于迁移内容。本机漂移库是 9/5，
     * 而纯按迁移建出来的库是 <b>2/1</b>（doctor1 是第二个账号，CARDIO 是第一个科室）。
     *
     * <p>2026-09-24 CI 第一次跑就把它红出来了，而且是 5 例一起红：排班挂在幽灵医生 9 上，
     * 问诊继承那个 doctorId，而登录进来的是真 doctor1（id=2），{@code /join} 判「这不是您的问诊」403。
     * 更阴的是 {@code POST /api/schedules} 对着不存在的 doctorId/departmentId <b>返回了 200</b>，
     * 所以失败点离成因隔了好几步。
     *
     * <p>从 {@code data.profile} 取则与库的历史无关 —— 值本身就是接口给的。
     */
    private long doctor1Id;
    private long departmentId;

    /** 种子药品：见 V2 迁移。1=阿司匹林 2=华法林 3=布洛芬 */
    private static final long ASPIRIN = 1L;
    private static final long WARFARIN = 2L;
    private static final long IBUPROFEN = 3L;

    /**
     * 主诉里刻意不含任何禁忌关键词（种子里的关键词是：胃溃疡 / 哮喘 / 妊娠 /
     * QT间期延长 / 肝病 / 活动性出血）。含了的话适应症维度会 BLOCK，
     * 而这条用例要验的是链路契约，不是禁忌命中。
     */
    private static final String COMPLAINT = "发热三天，最高 39.2℃，伴干咳";

    private String doctorToken;
    private String pharmacistToken;
    private long scheduleId;

    /**
     * 每个用例现发布一个排班，而不是去用种子排班。
     *
     * <p>理由有两条：种子排班的日期是写死的（2026-09-24 起的一周），日子一过就再也取不到；
     * 而 {@code publish} 是 <b>upsert</b>（已存在则 {@code resize}，保留已约出的量），
     * 所以固定日期也不会撞唯一键。这里再把日期随机撒到十年后 ——
     * 同一个日期被反复 resize 时，只要「已约出 < 总量」就一直是 OPEN，
     * 随机撒点让任何一天都远远到不了上限（{@code totalSlots} 上限 200）。
     */
    @BeforeEach
    void publishSlotAndSignIn() throws Exception {
        JsonNode doctorData = loginData(DOCTOR, DOCTOR_PASSWORD);
        doctorToken = doctorData.path("token").asText();
        doctor1Id = doctorData.path("profile").path("userId").asLong();
        departmentId = doctorData.path("profile").path("departmentId").asLong();

        // 取不到就当场停下：0 会让 publishSlot 发一个 doctorId=0 的排班，
        // 而那个请求同样返回 200，失败点被推到好几步之后（见字段注释里那次 403）。
        assertThat(doctor1Id).as("doctor1 的 profile 里没有 userId：登录响应变了？").isPositive();
        assertThat(departmentId).as("doctor1 的 profile 里没有 departmentId：医生档案缺科室，分诊会处处落空")
                .isPositive();

        pharmacistToken = login(PHARMACIST, PHARMACIST_PASSWORD);
        scheduleId = publishSlot();
    }

    @Test
    @DisplayName("全链路：挂号 → 付款 → 问诊 → 接诊 → 对话 → 开方 → 发药，且创建类响应的 createdAt 非空")
    void theWholePrescriptionChainWorksOverHttp() throws Exception {
        String patientToken = freshPatient("chain-ok-");

        // ---- 挂号 ----
        MvcResult booked = mockMvc.perform(authed(
                jsonPost("/api/appointments", "{\"scheduleId\":%d}".formatted(scheduleId)), patientToken)
                .header("Idempotency-Key", UUID.randomUUID().toString())).andReturn();
        assertThat(booked.getResponse().getStatus()).as(body(booked)).isEqualTo(200);

        JsonNode appointment = json(booked).path("data");
        assertThat(appointment.path("createdAt").isNull())
                .as("创建响应里的 createdAt 是空的：实体时间列缺 @Generated，Hibernate 插入后没有回读")
                .isFalse();
        assertThat(appointment.path("status").asText()).isEqualTo("PENDING_PAYMENT");
        long appointmentId = appointment.path("id").asLong();

        // 到期时间：响应里给的那个必须就是库里存下的那个。
        // 列是 DATETIME(3)，而 LocalDateTime.now() 带纳秒 —— 不截断的话 MySQL 会四舍五入，
        // 客户端照响应里的值倒计时就会比服务端早/晚几毫秒到期。
        LocalDateTime expiresAt = LocalDateTime.parse(appointment.path("expiresAt").asText());
        assertThat(expiresAt.getNano() % 1_000_000)
                .as("expiresAt 精度细于毫秒，写进 DATETIME(3) 会被改值")
                .isZero();
        MvcResult reread = mockMvc.perform(authed(get("/api/appointments/" + appointmentId), patientToken))
                .andReturn();
        assertThat(LocalDateTime.parse(json(reread).path("data").path("expiresAt").asText()))
                .as("创建响应里的到期时间与库里存的不是同一个值")
                .isEqualTo(expiresAt);

        // ---- 付款（幂等不验，那条在 AppointmentActiveSlotConstraintTest）----
        MvcResult paid = mockMvc.perform(authed(post("/api/appointments/" + appointmentId + "/pay"), patientToken))
                .andReturn();
        assertThat(paid.getResponse().getStatus()).as(body(paid)).isEqualTo(200);
        assertThat(json(paid).path("data").path("status").asText()).isEqualTo("BOOKED");

        // ---- 发起问诊 ----
        MvcResult created = mockMvc.perform(authed(jsonPost("/api/consultations", """
                {"appointmentId":%d,"chiefComplaint":"%s"}
                """.formatted(appointmentId, COMPLAINT)), patientToken)).andReturn();
        assertThat(created.getResponse().getStatus()).as(body(created)).isEqualTo(200);

        JsonNode consultation = json(created).path("data");
        assertThat(consultation.path("createdAt").isNull())
                .as("问诊创建响应里的 createdAt 是空的（同一个 @Generated 缺陷族）")
                .isFalse();
        assertThat(consultation.path("chiefComplaint").asText()).isEqualTo(COMPLAINT);
        assertThat(consultation.path("doctorId").asLong()).isEqualTo(doctor1Id);
        long consultationId = consultation.path("id").asLong();

        // ---- 医生接诊：不开方前必须先 IN_PROGRESS，状态机会挡住 ----
        MvcResult joined = mockMvc.perform(
                authed(post("/api/consultations/" + consultationId + "/join"), doctorToken)).andReturn();
        assertThat(joined.getResponse().getStatus()).as(body(joined)).isEqualTo(200);
        assertThat(json(joined).path("data").path("to").asText()).isEqualTo("IN_PROGRESS");
        assertThat(json(joined).path("data").path("changedStatus").asBoolean()).isTrue();

        // ---- 双方对话（中文往返）----
        MvcResult sent = mockMvc.perform(authed(jsonPost("/api/consultations/" + consultationId + "/messages", """
                {"content":"医生您好，我发烧三天了，最高 39.2℃。","clientMsgId":"%s"}
                """.formatted(UUID.randomUUID())), patientToken)).andReturn();
        assertThat(sent.getResponse().getStatus()).as(body(sent)).isEqualTo(200);

        JsonNode message = json(sent).path("data");
        assertThat(message.path("createdAt").isNull())
                .as("消息创建响应里的 createdAt 是空的（同一个 @Generated 缺陷族）")
                .isFalse();
        assertThat(message.path("content").asText()).isEqualTo("医生您好，我发烧三天了，最高 39.2℃。");
        assertThat(message.path("senderRole").asText()).isEqualTo("PATIENT");

        // ---- 问诊页读回来的那一份：详情 / 对话 / 增量游标 / 事件账本 / 对账 ----
        // 这几个是前端问诊页各 tab 的数据源。它们的字段名改一个，页面就是整块空白 ——
        // 而空白不会让任何一条既有测试变红。
        MvcResult consultationDetail = mockMvc.perform(
                authed(get("/api/consultations/" + consultationId), patientToken)).andReturn();
        assertThat(consultationDetail.getResponse().getStatus()).as(body(consultationDetail)).isEqualTo(200);
        JsonNode readBack = json(consultationDetail).path("data");
        assertThat(readBack.path("id").asLong()).isEqualTo(consultationId);
        assertThat(readBack.path("chiefComplaint").asText()).isEqualTo(COMPLAINT);
        assertThat(readBack.path("doctorId").asLong()).isEqualTo(doctor1Id);
        assertThat(readBack.path("status").asText()).isEqualTo("IN_PROGRESS");
        assertThat(readBack.path("createdAt").isNull())
                .as("详情里的 createdAt 也是空的（与创建响应同一个 @Generated 缺陷族）")
                .isFalse();

        MvcResult history = mockMvc.perform(
                authed(get("/api/consultations/" + consultationId + "/messages"), patientToken)).andReturn();
        assertThat(history.getResponse().getStatus()).as(body(history)).isEqualTo(200);
        JsonNode historyItems = json(history).path("data");
        assertThat(historyItems).hasSize(1);
        JsonNode firstMessage = historyItems.get(0);
        assertThat(firstMessage.path("senderRole").asText()).isEqualTo("PATIENT");
        assertThat(firstMessage.path("content").asText())
                .isEqualTo("医生您好，我发烧三天了，最高 39.2℃。");
        assertThat(firstMessage.path("createdAt").isNull()).isFalse();

        // 增量轮询的游标是 id 且**排他**。写成闭区间的话，客户端每次轮询都会把最后一条
        // 重复渲染一遍 —— 症状是「消息列表里偶尔出现两条一样的」，很难查到 polling 参数上。
        MvcResult afterLast = mockMvc.perform(authed(
                get("/api/consultations/" + consultationId + "/messages")
                        .param("afterId", String.valueOf(firstMessage.path("id").asLong())), patientToken))
                .andReturn();
        assertThat(json(afterLast).path("data"))
                .as("afterId 是排他的（id > afterId），不是「从这条开始」")
                .isEmpty();

        MvcResult events = mockMvc.perform(
                authed(get("/api/consultations/" + consultationId + "/events"), patientToken)).andReturn();
        assertThat(events.getResponse().getStatus()).as(body(events)).isEqualTo(200);
        JsonNode eventList = json(events).path("data");
        assertThat(eventList).as("事件账本一条都没有 —— 状态流转没落事件").isNotEmpty();
        long previousSeq = 0;
        for (JsonNode event : eventList) {
            // 账本的顺序由 seq 保证，不靠时间戳也不靠 id 自增 —— 这条就是那个保证
            assertThat(event.path("seq").asLong()).isGreaterThan(previousSeq);
            previousSeq = event.path("seq").asLong();
            assertThat(event.path("eventType").asText()).isNotBlank();
            assertThat(event.path("occurredAt").isNull()).isFalse();
        }

        // 对账：投影（consultation 行上的 status）与「把事件流重算一遍」必须一致。
        // 只给 ADMIN。它不产生任何业务动作，但它是唯一能证明「事件是真源头、不是装饰」的接口。
        MvcResult verified = mockMvc.perform(authed(
                get("/api/consultations/" + consultationId + "/verify"), login(ADMIN, ADMIN_PASSWORD))).andReturn();
        assertThat(verified.getResponse().getStatus()).as(body(verified)).isEqualTo(200);
        JsonNode check = json(verified).path("data");
        assertThat(check.path("consistent").asBoolean())
                .as("投影与事件重算对不上：%s（projected=%s/%s replayed=%s/%s）",
                        check.path("reason").asText(), check.path("projected").asText(),
                        check.path("projectedSeq").asLong(), check.path("replayed").asText(),
                        check.path("replayedSeq").asLong())
                .isTrue();

        // ---- 开方（单药，无相互作用 → 应当通过）----
        MvcResult issued = mockMvc.perform(authed(jsonPost("/api/prescriptions", """
                {"consultationId":%d,"items":[%s]}
                """.formatted(consultationId, item(ASPIRIN, "100", "1", 7))), doctorToken)).andReturn();
        assertThat(issued.getResponse().getStatus())
                .as("开方曾经恒定 500（占位处方号 44 字符撞 VARCHAR(32)）：%s", body(issued))
                .isEqualTo(200);

        JsonNode issue = json(issued).path("data");
        JsonNode prescription = issue.path("prescription");

        // 处方号：正式号格式 + 必须落在列宽之内。这两条一起才有意义 ——
        // 上一版的 bug 正是「格式是占位符」且「长度超了列宽」。
        String prescriptionNo = prescription.path("prescriptionNo").asText();
        assertThat(prescriptionNo).matches("RX\\d{14}");
        assertThat(prescriptionNo.length())
                .as("prescription_no 是 VARCHAR(32)，超了就是 500")
                .isLessThanOrEqualTo(32);
        assertThat(prescription.path("createdAt").isNull())
                .as("开方响应里的 createdAt 是空的（同一个 @Generated 缺陷族）")
                .isFalse();
        assertThat(prescription.path("status").asText())
                .as("单药没有相互作用可供比对，应当直接放行：%s", issue.path("review").path("summary").asText())
                .isEqualTo("APPROVED");
        assertThat(prescription.path("reviewSummary").asText()).contains("审方：");
        long prescriptionId = prescription.path("id").asLong();

        // 明细：DTO 字段名就是前端读的那些字面量
        assertThat(issue.path("items")).hasSize(1);
        JsonNode item = issue.path("items").get(0);
        assertThat(item.path("drugId").asLong()).isEqualTo(ASPIRIN);
        assertThat(item.path("dosageUnit").asText()).isEqualTo("mg");
        assertThat(item.path("frequency").asText()).isNotBlank();
        assertThat(item.path("route").asText()).isNotBlank();
        assertThat(item.path("timesPerDay").asInt()).isEqualTo(1);
        assertThat(item.path("durationDays").asInt()).isEqualTo(7);

        // 审方四维一个都不能少。少一维等于少跑一道关，而响应会看起来完全正常
        Set<String> dimensions = new LinkedHashSet<>();
        for (JsonNode dimension : issue.path("review").path("dimensions")) {
            dimensions.add(dimension.path("dimension").asText());
            assertThat(dimension.path("verdict").asText()).isNotBlank();
            assertThat(dimension.has("latencyMs")).as("维度必须报自己的耗时，否则「审方慢」无从归因").isTrue();
        }
        assertThat(dimensions)
                .as("审方维度少了一个：缺维度会被汇总层补成 ERROR，但那是兜底，不是这里该有的样子")
                .containsExactlyInAnyOrder("INTERACTION", "DOSAGE", "INDICATION", "SEMANTIC");

        // ---- 药师的三个接口：待审队列 / 详情 / 发药 ----
        MvcResult pending = mockMvc.perform(authed(get("/api/prescriptions/pending"), pharmacistToken)).andReturn();
        assertThat(pending.getResponse().getStatus()).as(body(pending)).isEqualTo(200);

        MvcResult detail = mockMvc.perform(
                authed(get("/api/prescriptions/" + prescriptionId), pharmacistToken)).andReturn();
        assertThat(detail.getResponse().getStatus()).as(body(detail)).isEqualTo(200);
        // 详情是嵌套结构，不是平铺 —— 前端按 data.prescription / data.items 取
        assertThat(json(detail).path("data").path("prescription").path("prescriptionNo").asText())
                .isEqualTo(prescriptionNo);
        assertThat(json(detail).path("data").path("items")).hasSize(1);

        MvcResult dispensed = mockMvc.perform(
                authed(post("/api/prescriptions/" + prescriptionId + "/dispense"), pharmacistToken)).andReturn();
        assertThat(dispensed.getResponse().getStatus()).as(body(dispensed)).isEqualTo(200);
        assertThat(json(dispensed).path("data").path("prescription").path("status").asText())
                .isEqualTo("DISPENSED");

        // ---- 一次问诊开过的方，医生和患者都从这里看历史 ----
        MvcResult byConsultation = mockMvc.perform(
                authed(get("/api/prescriptions/consultation/" + consultationId), patientToken)).andReturn();
        assertThat(byConsultation.getResponse().getStatus()).as(body(byConsultation)).isEqualTo(200);
        assertThat(json(byConsultation).path("data")).hasSize(1);
        assertThat(json(byConsultation).path("data").get(0).path("id").asLong()).isEqualTo(prescriptionId);
    }

    @Test
    @DisplayName("剂量超日上限 → BLOCK，处方被驳，药师发不出去（409/1007）")
    void anOverdoseIsBlockedAndCannotBeDispensed() throws Exception {
        long prescriptionId = issueAsDoctor("chain-dose-", ASPIRIN, "400", "1");

        MvcResult detail = mockMvc.perform(
                authed(get("/api/prescriptions/" + prescriptionId), pharmacistToken)).andReturn();
        JsonNode data = json(detail).path("data");
        assertThat(data.path("prescription").path("status").asText())
                .as("阿司匹林日上限 300mg，开了 400mg/日，必须被驳：%s",
                        data.path("prescription").path("reviewSummary").asText())
                .isEqualTo("REJECTED");
        assertThat(data.path("prescription").path("riskLevel").asText()).isEqualTo("BLOCK");

        MvcResult dispensed = mockMvc.perform(
                authed(post("/api/prescriptions/" + prescriptionId + "/dispense"), pharmacistToken)).andReturn();
        assertThat(dispensed.getResponse().getStatus()).isEqualTo(409);
        JsonNode failure = json(dispensed);
        assertThat(failure.path("code").asInt()).isEqualTo(1007);
        assertThat(failure.path("message").asText()).contains("未通过审核");
    }

    /**
     * 这条用的是种子里的 <b>MAJOR</b> 边（阿司匹林 → 华法林，机制「抗血小板与抗凝作用叠加」），
     * 它映射到 {@code ReviewVerdict.BLOCK}。两味药各自都在日上限之内 ——
     * 拦住它的只可能是相互作用维度。
     */
    @Test
    @DisplayName("MAJOR 相互作用必须阻断发药，而不是只给个警告")
    void aMajorInteractionBlocksDispensing() throws Exception {
        long prescriptionId = issueAsDoctor("chain-major-", ASPIRIN, "100", "1", WARFARIN, "2.5", "1");

        MvcResult issued = mockMvc.perform(
                authed(get("/api/prescriptions/" + prescriptionId), pharmacistToken)).andReturn();
        JsonNode data = json(issued).path("data");

        assertThat(data.path("prescription").path("riskLevel").asText())
                .as("%s", data.path("prescription").path("reviewSummary").asText())
                .isEqualTo("BLOCK");
        assertThat(data.path("prescription").path("status").asText()).isEqualTo("REJECTED");

        // 发药是药师这一侧的终态动作：机器能审，药必须有人签字才出库 ——
        // 而「未过审的方子签不了字」正是 PRESCRIPTION_NOT_REVIEWED 存在的理由。
        MvcResult dispensed = mockMvc.perform(
                authed(post("/api/prescriptions/" + prescriptionId + "/dispense"), pharmacistToken)).andReturn();
        assertThat(dispensed.getResponse().getStatus()).isEqualTo(409);
        assertThat(json(dispensed).path("code").asInt()).isEqualTo(1007);
    }

    @Test
    @DisplayName("MODERATE 相互作用是警告放行（WARN），风险等级抬到 MEDIUM 而不是把病人拦下")
    void aModerateInteractionWarnsButStillDispenses() throws Exception {
        long prescriptionId = issueAsDoctor("chain-mod-", ASPIRIN, "100", "1", IBUPROFEN, "200", "1");

        MvcResult issued = mockMvc.perform(
                authed(get("/api/prescriptions/" + prescriptionId), pharmacistToken)).andReturn();
        JsonNode data = json(issued).path("data");

        // 「有风险但可接受」：放行，但抬到 MEDIUM 让它进药师的复核队列
        assertThat(data.path("prescription").path("status").asText())
                .as("%s", data.path("prescription").path("reviewSummary").asText())
                .isEqualTo("APPROVED");
        assertThat(data.path("prescription").path("riskLevel").asText()).isEqualTo("MEDIUM");

        MvcResult dispensed = mockMvc.perform(
                authed(post("/api/prescriptions/" + prescriptionId + "/dispense"), pharmacistToken)).andReturn();
        assertThat(dispensed.getResponse().getStatus()).as(body(dispensed)).isEqualTo(200);
    }

    /**
     * 取消问诊这条只在 HTTP 层能验完：它要同时看「状态机答什么」和「挂号单跟着变成什么」，
     * 而这两件事分别由两个控制器暴露出来。
     *
     * <p>顺带钉住一条容易被当成 bug 的行为：<b>取消不归还号源</b> —— 号源是这次就诊占的席位，
     * 付款那一刻就用掉了；还回去等于让同一次挂号占两次席位。
     */
    @Test
    @DisplayName("问诊进行中可以取消，挂号单跟着变成 CANCELLED，而号源不退")
    void anInProgressConsultationCanBeCancelledAndTheSlotIsNotReturned() throws Exception {
        String patientToken = freshPatient("chain-cancel-");
        long appointmentId = bookAndPay(patientToken);

        MvcResult created = mockMvc.perform(authed(jsonPost("/api/consultations", """
                {"appointmentId":%d,"chiefComplaint":"%s"}
                """.formatted(appointmentId, COMPLAINT)), patientToken)).andReturn();
        long consultationId = json(created).path("data").path("id").asLong();
        mockMvc.perform(authed(post("/api/consultations/" + consultationId + "/join"), doctorToken)).andReturn();

        // 取消前记下号源余量：取消**不该**把它加回去
        int beforeCancel = jdbcTemplate.queryForObject(
                "SELECT remaining_slots FROM schedule WHERE id = ?", Integer.class, scheduleId);

        MvcResult cancelled = mockMvc.perform(authed(jsonPost(
                "/api/consultations/" + consultationId + "/cancel", "{\"reason\":\"患者自行结束\"}"),
                patientToken)).andReturn();
        assertThat(cancelled.getResponse().getStatus()).as(body(cancelled)).isEqualTo(200);
        assertThat(json(cancelled).path("data").path("from").asText()).isEqualTo("IN_PROGRESS");
        assertThat(json(cancelled).path("data").path("to").asText()).isEqualTo("CANCELLED");

        // 挂号单是同一个业务动作的另一半，它必须跟着走 —— 两条记录分叉的话，
        // 「我的挂号」里会一直挂着一张已经作废的单子
        MvcResult appointment = mockMvc.perform(
                authed(get("/api/appointments/" + appointmentId), patientToken)).andReturn();
        assertThat(json(appointment).path("data").path("status").asText()).isEqualTo("CANCELLED");

        assertThat(jdbcTemplate.queryForObject(
                "SELECT remaining_slots FROM schedule WHERE id = ?", Integer.class, scheduleId))
                .as("取消问诊把号源还回去了：一次挂号会因此占掉两个席位")
                .isEqualTo(beforeCancel);

        // 终态不可逆。再取消一次必须被状态机挡住并答 409/1005 ——
        // 而不是静默返回一个「成功」让调用方以为取消了两遍。
        MvcResult again = mockMvc.perform(authed(jsonPost(
                "/api/consultations/" + consultationId + "/cancel", "{}"), patientToken)).andReturn();
        assertThat(again.getResponse().getStatus()).as(body(again)).isEqualTo(409);
        assertThat(json(again).path("code").asInt()).isEqualTo(1005);
    }

    // ------------------------------------------------------------------ helpers

    /** 从零走到「医生开完方」，返回处方 id。剂量参数成对出现：drugId, dosage, timesPerDay。 */
    private long issueAsDoctor(String usernamePrefix, Object... drugArgs) throws Exception {
        assertThat(drugArgs.length % 3).as("参数必须成组：drugId, dosage, timesPerDay").isZero();

        String patientToken = freshPatient(usernamePrefix);
        long appointmentId = bookAndPay(patientToken);

        MvcResult created = mockMvc.perform(authed(jsonPost("/api/consultations", """
                {"appointmentId":%d,"chiefComplaint":"%s"}
                """.formatted(appointmentId, COMPLAINT)), patientToken)).andReturn();
        long consultationId = json(created).path("data").path("id").asLong();

        mockMvc.perform(authed(post("/api/consultations/" + consultationId + "/join"), doctorToken))
                .andReturn();

        StringBuilder items = new StringBuilder();
        for (int i = 0; i < drugArgs.length; i += 3) {
            if (i > 0) {
                items.append(',');
            }
            items.append(item((Long) drugArgs[i], (String) drugArgs[i + 1], (String) drugArgs[i + 2], 7));
        }

        MvcResult issued = mockMvc.perform(authed(jsonPost("/api/prescriptions", """
                {"consultationId":%d,"items":[%s]}
                """.formatted(consultationId, items)), doctorToken)).andReturn();
        assertThat(issued.getResponse().getStatus()).as("开方失败：%s", body(issued)).isEqualTo(200);
        return json(issued).path("data").path("prescription").path("id").asLong();
    }

    private long bookAndPay(String patientToken) throws Exception {
        MvcResult booked = mockMvc.perform(authed(
                jsonPost("/api/appointments", "{\"scheduleId\":%d}".formatted(scheduleId)), patientToken)
                .header("Idempotency-Key", UUID.randomUUID().toString())).andReturn();
        assertThat(booked.getResponse().getStatus()).as("挂号失败：%s", body(booked)).isEqualTo(200);
        long appointmentId = json(booked).path("data").path("id").asLong();

        MvcResult paid = mockMvc.perform(authed(post("/api/appointments/" + appointmentId + "/pay"), patientToken))
                .andReturn();
        assertThat(paid.getResponse().getStatus()).as("付款失败：%s", body(paid)).isEqualTo(200);
        return appointmentId;
    }

    /** 一条处方明细。剂量单位统一 mg —— 与种子里 {@code drug.dose_unit} 一致，否则剂量维度会记 WARN。 */
    private static String item(long drugId, String dosage, String timesPerDay, int quantity) {
        return """
                {"drugId":%d,"dosage":%s,"dosageUnit":"mg","frequency":"每日一次",\
                "timesPerDay":%s,"durationDays":7,"route":"口服","quantity":%d}\
                """.formatted(drugId, dosage, timesPerDay, quantity);
    }

    private long publishSlot() throws Exception {
        String adminToken = login(ADMIN, ADMIN_PASSWORD);
        // 撒到十年后：同一天被反复 resize 也远到不了 totalSlots 上限（DTO 卡在 200）
        LocalDate workDate = LocalDate.of(2030, 1, 1)
                .plusDays(ThreadLocalRandom.current().nextInt(3650));

        MvcResult result = mockMvc.perform(authed(jsonPost("/api/schedules", """
                {"doctorId":%d,"departmentId":%d,"workDate":"%s","period":"AM","totalSlots":50}
                """.formatted(doctor1Id, departmentId, workDate)), adminToken)).andReturn();
        assertThat(result.getResponse().getStatus()).as("发布排班失败：%s", body(result)).isEqualTo(200);
        return json(result).path("data").path("id").asLong();
    }
}
