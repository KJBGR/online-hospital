package com.onlinehospital.integration;

import com.onlinehospital.common.BizException;
import com.onlinehospital.domain.entity.Consultation;
import com.onlinehospital.domain.entity.ConsultationEvent;
import com.onlinehospital.domain.enums.ConsultationEventType;
import com.onlinehospital.domain.enums.ConsultationStatus;
import com.onlinehospital.domain.enums.UserRole;
import com.onlinehospital.repository.ConsultationEventRepository;
import com.onlinehospital.repository.ConsultationRepository;
import com.onlinehospital.security.CurrentUser;
import com.onlinehospital.service.consultation.ConsultationTransitionService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 事件溯源在**真 MySQL** 上的验证。
 *
 * 单测全用 mock，看不到这四件事，而它们恰好是这一层最容易在运行时炸掉的地方：
 *   1. {@code payload} 走 {@code @JdbcTypeCode(SqlTypes.JSON)} 落到 MySQL 原生 JSON 列的往返
 *      —— 本项目已经栽过一次同类问题（{@code @Enumerated(STRING)} 被映射成原生 ENUM）
 *   2. {@code uk_event_consult_seq} 唯一索引真的在挡重复 seq
 *   3. CAS 在**真事务 + 真行锁**下确实只放一个赢家
 *   4. 绕过事件直接改投影，对账能不能发现
 *
 * <b>MySQL 不可达时整类跳过</b>（{@link EnabledIf}），所以基础设施没起的外机上
 * {@code mvn test} 仍然是绿的 —— 但那不构成验证，只是没跑。
 * 默认端口取 dev compose 的映射（13306/16379），可用 MYSQL_PORT / REDIS_PORT 覆盖。
 */
@SpringBootTest
@EnabledIf("mysqlReachable")
class ConsultationEventSourcingIntegrationTest {

    private static final String MYSQL_HOST = env("MYSQL_HOST", "localhost");
    private static final String MYSQL_PORT = env("MYSQL_PORT", "13306");
    private static final String MYSQL_DB = env("MYSQL_DATABASE", "online_hospital");
    private static final String MYSQL_USER = env("MYSQL_USER", "root");
    private static final String MYSQL_PASSWORD = env("MYSQL_PASSWORD", "root123");
    private static final String REDIS_PORT = env("REDIS_PORT", "16379");

    /** uk_consult_appointment 是唯一索引，每个用例得用没被占过的 appointment_id。 */
    private static final AtomicLong APPOINTMENT_SEQ = new AtomicLong(System.nanoTime() % 1_000_000_000L);

    @DynamicPropertySource
    static void pointAtTheDevInfra(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> "jdbc:mysql://%s:%s/%s".formatted(MYSQL_HOST, MYSQL_PORT, MYSQL_DB)
                + "?useUnicode=true&characterEncoding=UTF-8&serverTimezone=Asia/Shanghai"
                + "&allowPublicKeyRetrieval=true&useSSL=false");
        registry.add("spring.datasource.username", () -> MYSQL_USER);
        registry.add("spring.datasource.password", () -> MYSQL_PASSWORD);
        registry.add("spring.data.redis.port", () -> REDIS_PORT);
        // 调度中心不参与这一层的验证，开着只会让上下文启动依赖另一个容器
        registry.add("xxl.job.enabled", () -> "false");
    }

    @Autowired
    private ConsultationRepository consultationRepository;
    @Autowired
    private ConsultationEventRepository eventRepository;
    @Autowired
    private ConsultationTransitionService transitionService;
    @Autowired
    private JdbcTemplate jdbcTemplate;

    private Long consultationId;

    @BeforeEach
    void insertABornConsultation() {
        Consultation consultation = new Consultation();
        consultation.setAppointmentId(APPOINTMENT_SEQ.incrementAndGet());
        consultation.setPatientId(1001L);
        consultation.setDoctorId(2002L);
        consultation.setDepartmentId(3003L);
        consultation.setStatus(ConsultationStatus.CREATED);
        consultationId = consultationRepository.save(consultation).getId();
    }

    @AfterEach
    void cleanUp() {
        if (consultationId == null) {
            return;
        }
        eventRepository.deleteAll(eventRepository.findByConsultationIdOrderBySeqAsc(consultationId));
        consultationRepository.deleteById(consultationId);
    }

    @Test
    @DisplayName("真库上走完整条链路：投影与事件重算一致，行数与 seq 都对得上")
    void fullLifecycleStaysConsistent() {
        transitionService.apply(consultationId, ConsultationEventType.CREATED, Map.of(), null);
        transitionService.apply(consultationId, ConsultationEventType.ASSIGNED, Map.of("doctorId", 2002L), doctor());
        transitionService.apply(consultationId, ConsultationEventType.DOCTOR_JOINED, Map.of(), doctor());
        transitionService.apply(consultationId, ConsultationEventType.MESSAGE_SENT, Map.of("text", "您好"), doctor());
        transitionService.apply(consultationId, ConsultationEventType.PRESCRIPTION_ISSUED, Map.of("rxId", 88L), doctor());
        transitionService.apply(consultationId, ConsultationEventType.REVIEW_DONE, Map.of("approved", true), pharmacist());

        ConsultationTransitionService.ProjectionCheck check = transitionService.verifyProjection(consultationId);
        assertThat(check.consistent()).as("对账原因: %s", check.reason()).isTrue();

        Map<String, Object> row = jdbcTemplate.queryForMap(
                "SELECT status, last_seq FROM consultation WHERE id = ?", consultationId);
        assertThat(row.get("status")).isEqualTo("FINISHED");
        assertThat(((Number) row.get("last_seq")).longValue()).isEqualTo(6L);

        // seq 连续且从 1 开始 —— uk_event_consult_seq 只能保证不重复，连续性得自己看
        List<Long> seqs = jdbcTemplate.queryForList(
                "SELECT seq FROM consultation_event WHERE consultation_id = ? ORDER BY seq", Long.class, consultationId);
        assertThat(seqs).containsExactly(1L, 2L, 3L, 4L, 5L, 6L);
    }

    @Test
    @DisplayName("时间戳先写者胜：审方打回再进 IN_PROGRESS 不重置 started_at，结束才写 finished_at")
    void timestampsAreFirstWriteWins() {
        transitionService.apply(consultationId, ConsultationEventType.CREATED, Map.of(), null);
        transitionService.apply(consultationId, ConsultationEventType.ASSIGNED, Map.of(), doctor());
        transitionService.apply(consultationId, ConsultationEventType.DOCTOR_JOINED, Map.of(), doctor());

        // 塞一个一眼能认出来的时刻。不用「先记下刚写的值再比对」，是因为两次进入 IN_PROGRESS
        // 完全可能落在同一毫秒里（列是 DATETIME(3)），真被覆盖了断言也看不出来 ——
        // 一条会随机变绿的测试比没有更糟。
        jdbcTemplate.update("UPDATE consultation SET started_at = '2020-01-01 12:00:00' WHERE id = ?", consultationId);

        transitionService.apply(consultationId, ConsultationEventType.PRESCRIPTION_ISSUED, Map.of(), doctor());
        transitionService.apply(consultationId, ConsultationEventType.REVIEW_DONE, Map.of("approved", false), pharmacist());

        // 时间列交给 MySQL 自己格式化成字符串再比：Connector/J 8 对 DATETIME 可能回 LocalDateTime
        // （toString 是 "2020-01-01T12:00"），直接 toString 比会得到一个跟被测行为无关的红。
        Map<String, Object> midCycle = jdbcTemplate.queryForMap(
                "SELECT status, DATE_FORMAT(started_at, '%Y-%m-%d %H:%i:%s') AS started_at, "
                        + "DATE_FORMAT(finished_at, '%Y-%m-%d %H:%i:%s') AS finished_at "
                        + "FROM consultation WHERE id = ?", consultationId);
        assertThat(midCycle.get("status")).isEqualTo("IN_PROGRESS");
        // 打回这一支的 target 就是 IN_PROGRESS，服务会把 now 当参数传下去 ——
        // 所以这条断言真正钉的是 SQL 侧的 COALESCE：没有它，问诊时长会被一次改方重置。
        assertThat(midCycle.get("started_at"))
                .as("审方打回重新进入 IN_PROGRESS 不该重置问诊开始时刻")
                .isEqualTo("2020-01-01 12:00:00");
        assertThat(midCycle.get("finished_at")).as("还没结束就不该有结束时刻").isNull();

        transitionService.apply(consultationId, ConsultationEventType.PRESCRIPTION_ISSUED, Map.of(), doctor());
        transitionService.apply(consultationId, ConsultationEventType.REVIEW_DONE, Map.of("approved", true), pharmacist());

        Map<String, Object> finished = jdbcTemplate.queryForMap(
                "SELECT status, DATE_FORMAT(started_at, '%Y-%m-%d %H:%i:%s') AS started_at, "
                        + "DATE_FORMAT(finished_at, '%Y-%m-%d %H:%i:%s') AS finished_at "
                        + "FROM consultation WHERE id = ?", consultationId);
        assertThat(finished.get("status")).isEqualTo("FINISHED");
        assertThat(finished.get("started_at")).isEqualTo("2020-01-01 12:00:00");
        assertThat(finished.get("finished_at")).as("结束时刻该是本次迁移写进去的").isNotNull();
    }

    @Test
    @DisplayName("payload 在 MySQL 原生 JSON 列上往返：中文、嵌套、数字都不走样")
    void payloadRoundTripsThroughTheJsonColumn() {
        Map<String, Object> payload = Map.of(
                "text", "您好，最近哪里不舒服？",
                "severity", 3,
                "vitals", Map.of("temperature", "38.5", "unit", "℃"));

        transitionService.apply(consultationId, ConsultationEventType.CREATED, payload, doctor());

        List<ConsultationEvent> events = eventRepository.findByConsultationIdOrderBySeqAsc(consultationId);
        assertThat(events).hasSize(1);
        assertThat(events.get(0).getPayload())
                .containsEntry("text", "您好，最近哪里不舒服？")
                .containsEntry("severity", 3)
                .containsEntry("vitals", Map.of("temperature", "38.5", "unit", "℃"));

        // 再走一遍原始 SQL：确认落库的是能被 SQL 直接查询的 JSON，而不是转义后的字符串
        String asText = jdbcTemplate.queryForObject(
                "SELECT JSON_UNQUOTE(JSON_EXTRACT(payload, '$.vitals.unit')) "
                        + "FROM consultation_event WHERE consultation_id = ?", String.class, consultationId);
        assertThat(asText).isEqualTo("℃");
    }

    @Test
    @DisplayName("同一问诊下重复 seq 被唯一索引挡下 —— 这是事件表最后一道防线")
    void duplicateSeqIsRejectedByTheUniqueIndex() {
        transitionService.apply(consultationId, ConsultationEventType.CREATED, Map.of(), null);

        assertThatThrownBy(() -> jdbcTemplate.update(
                "INSERT INTO consultation_event "
                        + "(consultation_id, seq, event_type, payload, occurred_at) "
                        + "VALUES (?, ?, 'MESSAGE_SENT', '{}', NOW(3))",
                consultationId, 1L))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    @DisplayName("两个线程同时分配医生：只产生一条 ASSIGNED 事件，落败方拿到业务异常而不是脏数据")
    void concurrentTransitionsLeaveExactlyOneWinner() throws Exception {
        transitionService.apply(consultationId, ConsultationEventType.CREATED, Map.of(), null);

        int racers = 2;
        ExecutorService pool = Executors.newFixedThreadPool(racers);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<String>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < racers; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    try {
                        transitionService.apply(consultationId, ConsultationEventType.ASSIGNED, Map.of(), doctor());
                        return "ok";
                    } catch (BizException ex) {
                        return ex.errorCode().name();
                    }
                }));
            }
            start.countDown();

            List<String> outcomes = new ArrayList<>();
            for (Future<String> f : futures) {
                outcomes.add(f.get(30, TimeUnit.SECONDS));
            }

            // 落败方拿哪个错取决于它是在对方 commit 之前还是之后读到状态：
            // 之前读 → CAS 打空（CONCURRENT_MODIFICATION）；之后读 → 状态机直接拒（ILLEGAL_STATE_TRANSITION）。
            // 两个都对，所以只断言「恰好一个赢」，不去钉死输法 —— 那会变成一条会随机翻的测试。
            assertThat(outcomes).containsOnlyOnce("ok");
            assertThat(outcomes).allSatisfy(o -> assertThat(o)
                    .isIn("ok", "CONCURRENT_MODIFICATION", "ILLEGAL_STATE_TRANSITION"));
        } finally {
            pool.shutdownNow();
        }

        // 真正要守住的不变量：一条 ASSIGNED 事件，一份号源，没有重复 seq
        List<Long> seqs = jdbcTemplate.queryForList(
                "SELECT seq FROM consultation_event WHERE consultation_id = ? ORDER BY seq", Long.class, consultationId);
        assertThat(seqs).containsExactly(1L, 2L);

        long assignedCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM consultation_event WHERE consultation_id = ? AND event_type = 'ASSIGNED'",
                Long.class, consultationId);
        assertThat(assignedCount).isEqualTo(1L);

        Map<String, Object> row = jdbcTemplate.queryForMap(
                "SELECT status, last_seq FROM consultation WHERE id = ?", consultationId);
        assertThat(row.get("status")).isEqualTo("WAITING");
        assertThat(((Number) row.get("last_seq")).longValue()).isEqualTo(2L);
    }

    @Test
    @DisplayName("绕过事件直接改投影：对账必须发现，且不自动修复")
    void projectionTamperingIsDetected() {
        transitionService.apply(consultationId, ConsultationEventType.CREATED, Map.of(), null);
        transitionService.apply(consultationId, ConsultationEventType.ASSIGNED, Map.of(), doctor());
        transitionService.apply(consultationId, ConsultationEventType.DOCTOR_JOINED, Map.of(), doctor());

        // 模拟「有人用 SQL 手改了一把」：事件流还停在 IN_PROGRESS，投影说已取消
        jdbcTemplate.update("UPDATE consultation SET status = 'CANCELLED' WHERE id = ?", consultationId);

        ConsultationTransitionService.ProjectionCheck check = transitionService.verifyProjection(consultationId);

        assertThat(check.consistent()).isFalse();
        assertThat(check.projected()).isEqualTo(ConsultationStatus.CANCELLED);
        assertThat(check.replayed()).isEqualTo(ConsultationStatus.IN_PROGRESS);

        // 不修复：不一致有两种相反成因，自动修会把错误的那一种固化
        Map<String, Object> row = jdbcTemplate.queryForMap(
                "SELECT status FROM consultation WHERE id = ?", consultationId);
        assertThat(row.get("status")).isEqualTo("CANCELLED");
    }

    /** 探活：基础设施没起的时候整类跳过，而不是让每次 mvn test 都因为连不上库而红。 */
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

    private static CurrentUser doctor() {
        return new CurrentUser(2002L, UserRole.DOCTOR);
    }

    private static CurrentUser pharmacist() {
        return new CurrentUser(4004L, UserRole.PHARMACIST);
    }
}
