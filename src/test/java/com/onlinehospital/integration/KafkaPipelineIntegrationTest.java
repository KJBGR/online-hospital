package com.onlinehospital.integration;

import com.onlinehospital.domain.entity.Notification;
import com.onlinehospital.domain.enums.ConsultationEventType;
import com.onlinehospital.domain.enums.NotificationCategory;
import com.onlinehospital.domain.enums.UserRole;
import com.onlinehospital.messaging.EventPublisher;
import com.onlinehospital.messaging.KafkaTopics;
import com.onlinehospital.messaging.NotificationPolicy;
import com.onlinehospital.messaging.payload.ConsultationNotificationEvent;
import com.onlinehospital.messaging.payload.ReviewTask;
import com.onlinehospital.repository.NotificationRepository;
import com.onlinehospital.service.deadletter.DeadLetterService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.domain.PageRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 消息链路的**真 broker** 验证：生产者 → 反序列化 → 三层去重 → 路由 → 落库，
 * 以及失败路径 → 重试 → 死信 → 归档。
 *
 * 单测把这一层全 mock 掉了，于是有四件事只有跑真 broker 才看得见：
 * <ol>
 *   <li><b>工厂的属性真的被读取了。</b> 自定义容器工厂不读 {@code spring.kafka.consumer.*}，
 *       这类「配置项看似生效、实则零读者」的问题在 mock 掉 ConsumerFactory 之后不可能暴露。</li>
 *   <li><b>序列化往返。</b> 生产端用 {@code JsonSerializer}、消费端按显式类型声明反序列化，
 *       两边对不上只会在运行期报错 —— 而这正是关掉 {@code __TypeId__} 头的代价。</li>
 *   <li><b>去重键的粒度。</b> 「幂等键取事件 id 而不是问诊 id」这条只在真唯一索引下才验得了。</li>
 *   <li><b>{@code kafka_deliveryAttempt} 头的解码。</b> 它是二进制 int，读法写错只会安静地得到 null。</li>
 * </ol>
 *
 * <b>基础设施不可达时整类跳过</b>（{@link EnabledIf}）—— 外机上 {@code mvn test} 仍然是绿的，
 * 但那不构成验证，只是没跑。默认端口取 dev compose 的映射，可用环境变量覆盖。
 *
 * <b>这个类会向真 topic 发消息、往真库写行。</b> 因此：id 一律用跑不重复的值
 * （见 {@link #UNIQUE}），清理只删自己造出来的那些行 —— 绝不 {@code deleteAll}，
 * 开发库里有别人手动造的数据。
 */
@SpringBootTest
@EnabledIf("infrastructureReachable")
class KafkaPipelineIntegrationTest {

    private static final String KAFKA_HOST = env("KAFKA_HOST", "localhost");
    private static final String KAFKA_PORT = env("KAFKA_PORT", "9092");
    private static final String MYSQL_HOST = env("MYSQL_HOST", "localhost");
    private static final String MYSQL_PORT = env("MYSQL_PORT", "13306");
    private static final String MYSQL_DB = env("MYSQL_DATABASE", "online_hospital");
    private static final String MYSQL_USER = env("MYSQL_USER", "root");
    private static final String MYSQL_PASSWORD = env("MYSQL_PASSWORD", "root123");
    private static final String REDIS_PORT = env("REDIS_PORT", "16379");

    /**
     * 每次运行换一个基准。所有造出来的 id 都从它派生，于是同一台机器上反复跑不会互相撞上：
     * 撞上会让「第二条通知被唯一键吞掉」这个**正常行为**伪装成测试失败，排查方向完全错。
     *
     * 取绝对值是因为 {@code System.nanoTime()} 可以是负数（Windows 上就见过），
     * 负的 recipient_id 虽然能插进去，但排障时看着像个 bug。
     */
    private static final long UNIQUE = Math.abs(System.nanoTime() % 1_000_000L) * 1000L;

    /** 等待真 broker 投递 + 消费的预算。第一次 poll 要走一次 rebalance，给宽一点。 */
    private static final long AWAIT_TIMEOUT_MILLIS = 30_000L;

    /** 断言「什么都没有发生」时的静默期。见 {@link #replayingTheSameMessageIdWritesOneRow}。 */
    private static final long QUIET_PERIOD_MILLIS = 3_000L;

    @DynamicPropertySource
    static void pointAtTheDevInfra(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> "jdbc:mysql://%s:%s/%s".formatted(MYSQL_HOST, MYSQL_PORT, MYSQL_DB)
                + "?useUnicode=true&characterEncoding=UTF-8&serverTimezone=Asia/Shanghai"
                + "&allowPublicKeyRetrieval=true&useSSL=false");
        registry.add("spring.datasource.username", () -> MYSQL_USER);
        registry.add("spring.datasource.password", () -> MYSQL_PASSWORD);
        registry.add("spring.data.redis.port", () -> REDIS_PORT);
        registry.add("spring.kafka.bootstrap-servers", () -> "%s:%s".formatted(KAFKA_HOST, KAFKA_PORT));
        // 调度中心不参与这一层的验证，开着只会让上下文启动再依赖一个容器
        registry.add("xxl.job.enabled", () -> "false");
    }

    @Autowired
    private EventPublisher eventPublisher;
    @Autowired
    private NotificationRepository notificationRepository;
    @Autowired
    private DeadLetterService deadLetterService;
    @Autowired
    private JdbcTemplate jdbcTemplate;

    private final List<Long> createdRecipientIds = new ArrayList<>();
    private final List<String> createdMessageIds = new ArrayList<>();
    private final List<String> createdPrescriptionKeys = new ArrayList<>();

    @AfterEach
    void cleanUpOnlyWhatThisTestCreated() {
        for (Long recipientId : createdRecipientIds) {
            jdbcTemplate.update("DELETE FROM notification WHERE recipient_id = ?", recipientId);
        }
        for (String messageId : createdMessageIds) {
            jdbcTemplate.update("DELETE FROM consumed_message WHERE message_id = ?", messageId);
            jdbcTemplate.update("DELETE FROM dead_letter WHERE message_id = ?", messageId);
        }
        // 没有 messageId 头的死信按 key 找（通知那条是故意的畸形消息，没有可去重的 id）
        for (String key : createdPrescriptionKeys) {
            jdbcTemplate.update("DELETE FROM dead_letter WHERE message_key = ?", key);
        }
        createdRecipientIds.clear();
        createdMessageIds.clear();
        createdPrescriptionKeys.clear();
    }

    // ------------------------------------------------------------------ 正常路径

    @Test
    @DisplayName("一张问诊里两张处方先后过审 → 两条通知都发得出来（幂等键必须是事件，不是问诊）")
    void twoPrescriptionsInOneConsultationBothNotify() {
        long consultationId = UNIQUE + 1;
        long patientId = UNIQUE + 2;
        long doctorId = UNIQUE + 3;
        long firstEventId = UNIQUE + 4;
        long secondEventId = UNIQUE + 5;
        long firstPrescriptionId = UNIQUE + 6;
        long secondPrescriptionId = UNIQUE + 7;

        trackRecipient(patientId);
        publishReviewDone(firstEventId, consultationId, patientId, doctorId, firstPrescriptionId);
        publishReviewDone(secondEventId, consultationId, patientId, doctorId, secondPrescriptionId);

        List<Notification> notifications = awaitNotifications(patientId, 2);

        // 这一条是 V4 那处静默丢数据的回归测试。当时幂等键是 (recipient_id, event_type, ref_id)，
        // ref_id 取的是 consultationId —— 于是同一张问诊里第二张处方的通知撞上第一张的键，
        // 被消费者的「唯一键冲突 = 已经通知过了」当成一次无声的成功。
        assertThat(notifications)
                .as("同一问诊下两张处方的 REVIEW_DONE 是两条独立通知")
                .extracting(Notification::getSourceId)
                .containsExactlyInAnyOrder(firstEventId, secondEventId);
        assertThat(notifications)
                .as("跳转目标各自指向自己的处方，不能都指向问诊")
                .extracting(Notification::getTargetId)
                .containsExactlyInAnyOrder(firstPrescriptionId, secondPrescriptionId);
        assertThat(notifications).allSatisfy(n -> {
            assertThat(n.getRecipientRole()).isEqualTo(UserRole.PATIENT);
            assertThat(n.getCategory()).isEqualTo(NotificationCategory.PRESCRIPTION);
            assertThat(n.getSourceType()).isEqualTo(NotificationPolicy.SOURCE_CONSULTATION_EVENT);
            assertThat(n.getTargetType()).isEqualTo(NotificationPolicy.TARGET_PRESCRIPTION);
        });
    }

    @Test
    @DisplayName("同一条消息重投两次、messageId 相同 → 只落一条通知（前两层去重真的在跑）")
    void replayingTheSameMessageIdWritesOneRow() {
        long consultationId = UNIQUE + 11;
        long patientId = UNIQUE + 12;
        long doctorId = UNIQUE + 13;
        long eventId = UNIQUE + 14;

        trackRecipient(patientId);
        ConsultationNotificationEvent event = new ConsultationNotificationEvent(
                eventId, consultationId, patientId, doctorId,
                ConsultationEventType.DOCTOR_JOINED.name(), Map.of(), doctorId);

        // 复用同一个 messageId 投两次：这就是 at-least-once 的真实形态 ——
        // 生产者重试、消费者 rebalance 后重放，都会产生同 id 的第二条消息。
        String messageId = eventPublisher.publish(
                KafkaTopics.CONSULTATION_NOTIFY, String.valueOf(consultationId), event);
        trackMessageId(messageId);
        awaitNotifications(patientId, 1);
        awaitConsumedMessage(messageId);

        eventPublisher.publish(KafkaTopics.CONSULTATION_NOTIFY, String.valueOf(consultationId), messageId, event);

        // 第二条要断言的是「什么都没发生」，只能给它一段时间再看。选 3 秒而不是更短：
        // 消费者是同一个进程里的另一个线程，投递本身是毫秒级的，3 秒足够暴露
        // 「第二条也插进去了」这类真问题，而不至于因为抖一下就红。
        sleep(QUIET_PERIOD_MILLIS);

        assertThat(notificationRepository
                .findByRecipientIdAndSourceTypeAndSourceId(
                        patientId, NotificationPolicy.SOURCE_CONSULTATION_EVENT, eventId))
                .as("第二条被去重挡住，不该再多一行")
                .isPresent();
        assertThat(countNotifications(patientId)).as("仍然只有一条").isEqualTo(1L);

        // 第二层也只该有一条：第二次消费在 acquire 处就返回了，走不到 markConsumed。
        // 这条断言比上面那条更接近机制本身 —— 上面那条靠唯一键也能成立。
        assertThat(countConsumed(messageId)).as("consumed_message 也只有一行").isEqualTo(1L);
    }

    // ------------------------------------------------------------------ 失败路径

    @Test
    @DisplayName("处方不存在 → 不重试、直接进死信，归档里原 topic / key / messageId / 异常都在")
    void aBizRejectionEndsUpInTheDeadLetterTable() {
        long prescriptionId = UNIQUE + 21;
        long consultationId = UNIQUE + 22;
        String key = String.valueOf(prescriptionId);
        createdPrescriptionKeys.add(key);

        // 不存在的处方 id：服务抛 NOT_FOUND，而 BizException 被划为「不重试」——
        // 确定性的业务拒绝重试 4 次只是白等 15 秒再进死信。所以这条应该很快落地。
        String messageId = eventPublisher.publish(KafkaTopics.PRESCRIPTION_REVIEW, key,
                new ReviewTask(prescriptionId, consultationId, "一维异常"));
        trackMessageId(messageId);

        Map<String, Object> row = awaitDeadLetter(messageId);

        assertThat(row.get("topic"))
                .as("归档的是原 topic 而不是 DLT —— 排障的人要按原来的 topic 找")
                .isEqualTo(KafkaTopics.PRESCRIPTION_REVIEW);
        assertThat(row.get("consumer_group")).isEqualTo(KafkaTopics.GROUP_REVIEW);
        assertThat(row.get("message_key")).isEqualTo(key);
        assertThat(row.get("message_id")).as("oh-message-id 头必须活着穿过重试与死信投递").isEqualTo(messageId);
        assertThat((String) row.get("error_class")).contains("BizException");
        assertThat((String) row.get("error_message")).contains("处方不存在");
        assertThat(row.get("status")).isEqualTo("PENDING");
        assertThat(((Number) row.get("attempts")).intValue())
                .as("不重试的失败只投递过一次")
                .isEqualTo(1);
    }

    /**
     * 一条缺了幂等键的通知事件 → 走满重试 → 进死信，并且 attempts 记的是**真次数**。
     *
     * 这个用例存在的理由是它同时钉住两件事，而这两件事都只能这么测：
     * <ul>
     *   <li>缺 eventId 的消息**不能安静地 ack**：没有幂等键就没有去重，静默跳过等于丢消息。</li>
     *   <li>{@code attempts} 一栏读的是真的投递次数。它是二进制 int 头，读法写错只会得到 null，
     *       而那一栏在表里看起来只是「没填」—— 一条不会报错的错误。要区分「读对了」和
     *       「读到的是别的次数」，就得造一条**真的重试过**的消息：通知链固定重试 2 次，
     *       加上首次共 3 次投递，所以这一栏必须是 3 —— 若写成 1，说明读到的不是这条消息的
     *       次数（比如被死信消费者自己那一次投递覆盖了）。</li>
     * </ul>
     */
    @Test
    @DisplayName("缺 eventId 的通知事件不被静默 ack → 重试 3 次投递后进死信，attempts 记 3")
    void aMessageWithoutAnIdempotencyKeyIsRetriedThenArchived() {
        long consultationId = UNIQUE + 31;
        String key = String.valueOf(consultationId);
        createdPrescriptionKeys.add(key);

        ConsultationNotificationEvent broken = new ConsultationNotificationEvent(
                null, consultationId, UNIQUE + 32, UNIQUE + 33,
                ConsultationEventType.DOCTOR_JOINED.name(), Map.of(), UNIQUE + 33);

        String messageId = eventPublisher.publish(KafkaTopics.CONSULTATION_NOTIFY, key, broken);
        trackMessageId(messageId);

        Map<String, Object> row = awaitDeadLetter(messageId);

        assertThat(row.get("topic")).isEqualTo(KafkaTopics.CONSULTATION_NOTIFY);
        assertThat(row.get("consumer_group")).isEqualTo(KafkaTopics.GROUP_NOTIFY);
        assertThat((String) row.get("error_class")).contains("IllegalStateException");
        assertThat((String) row.get("error_message")).contains("eventId");
        assertThat(((Number) row.get("attempts")).intValue())
                .as("通知链 FixedBackOff(500ms, 2) = 首次 + 2 次重试")
                .isEqualTo(3);
    }

    @Test
    @DisplayName("重投一条死信 → 真的回到 topic 又被消费了一次，不是悄无声息地什么也没做")
    void replayingADeadLetterGoesBackThroughTheTopic() {
        long prescriptionId = UNIQUE + 41;
        long consultationId = UNIQUE + 42;
        String key = String.valueOf(prescriptionId);
        createdPrescriptionKeys.add(key);

        String messageId = eventPublisher.publish(KafkaTopics.PRESCRIPTION_REVIEW, key,
                new ReviewTask(prescriptionId, consultationId, "一维异常"));
        trackMessageId(messageId);
        awaitDeadLetter(messageId);

        Long id = jdbcTemplate.queryForObject(
                "SELECT id FROM dead_letter WHERE message_id = ? ORDER BY id DESC LIMIT 1", Long.class, messageId);

        assertThat(deadLetterService.replay(id)).as("第一次重投：这行是 PENDING，应该真的投出去").isTrue();

        // 处方依然不存在，所以它必然**再次失败、再次归档** —— 这正是一路查到底的证据：
        // 消息确实重新进了 topic、被反序列化成 ReviewTask、又走到了业务层。
        // 只断言「方法返回 true」是不够的：那句 true 只表示 broker 收下了。
        awaitDeadLetterCount(messageId, 2);

        Map<String, Object> replayed = jdbcTemplate.queryForMap(
                "SELECT payload, error_class, status FROM dead_letter WHERE message_id = ? ORDER BY id DESC LIMIT 1",
                messageId);
        assertThat((String) replayed.get("error_class"))
                .as("归档里的 payload 是 Map，投回去要能重新绑定成 ReviewTask 才走得到业务层")
                .contains("BizException");

        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM dead_letter WHERE id = ?", String.class, id))
                .as("原记录的处置状态已落库")
                .isEqualTo("REPLAYED");

        // 再点一次：已经不是 PENDING 了，什么都不做
        assertThat(deadLetterService.replay(id)).isFalse();
    }

    @Test
    @DisplayName("丢弃一条死信：状态改掉，记录留着（死信表的价值是它记着曾经出过什么事）")
    void discardingKeepsTheRecordButChangesTheStatus() {
        long prescriptionId = UNIQUE + 51;
        String key = String.valueOf(prescriptionId);
        createdPrescriptionKeys.add(key);

        String messageId = eventPublisher.publish(KafkaTopics.PRESCRIPTION_REVIEW, key,
                new ReviewTask(prescriptionId, UNIQUE + 52, "一维异常"));
        trackMessageId(messageId);
        awaitDeadLetter(messageId);

        Long id = jdbcTemplate.queryForObject(
                "SELECT id FROM dead_letter WHERE message_id = ? ORDER BY id DESC LIMIT 1", Long.class, messageId);

        assertThat(deadLetterService.discard(id)).isTrue();
        assertThat(deadLetterService.discard(id)).as("重复丢弃返回 false，不是错误").isFalse();

        Map<String, Object> row = jdbcTemplate.queryForMap(
                "SELECT status, payload FROM dead_letter WHERE id = ?", id);
        assertThat(row.get("status")).isEqualTo("DISCARDED");
        assertThat(row.get("payload")).as("记录没有被删掉").isNotNull();
    }

    // ------------------------------------------------------------------ 工具

    private void publishReviewDone(long eventId, long consultationId, long patientId,
                                   long doctorId, long prescriptionId) {
        ConsultationNotificationEvent event = new ConsultationNotificationEvent(
                eventId, consultationId, patientId, doctorId,
                ConsultationEventType.REVIEW_DONE.name(),
                Map.of("approved", true, "prescriptionId", prescriptionId),
                // 系统事件：审方结论的 actor 是 NULL，这正是路由表里不能靠「谁不是发起人就是收件人」的原因
                null);
        String messageId = eventPublisher.publish(
                KafkaTopics.CONSULTATION_NOTIFY, String.valueOf(consultationId), event);
        trackMessageId(messageId);
    }

    private List<Notification> awaitNotifications(long recipientId, int expected) {
        await("等待 %d 条通知落库 recipientId=%d".formatted(expected, recipientId),
                () -> countNotifications(recipientId) >= expected);
        return notificationRepository.findByRecipientIdOrderByCreatedAtDesc(
                recipientId, PageRequest.of(0, 50)).getContent();
    }

    private void awaitConsumedMessage(String messageId) {
        await("等待 messageId=%s 落进 consumed_message".formatted(messageId),
                () -> countConsumed(messageId) > 0);
    }

    private Map<String, Object> awaitDeadLetter(String messageId) {
        await("等待 messageId=%s 进死信".formatted(messageId),
                () -> countDeadLetter(messageId) > 0);
        return jdbcTemplate.queryForMap(
                "SELECT topic, consumer_group, message_key, message_id, error_class, error_message, attempts, status "
                        + "FROM dead_letter WHERE message_id = ? ORDER BY id DESC LIMIT 1", messageId);
    }

    private long countNotifications(long recipientId) {
        return jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM notification WHERE recipient_id = ?", Long.class, recipientId);
    }

    private long countConsumed(String messageId) {
        return jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM consumed_message WHERE message_id = ?", Long.class, messageId);
    }

    private long countDeadLetter(String messageId) {
        return jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM dead_letter WHERE message_id = ?", Long.class, messageId);
    }

    private void awaitDeadLetterCount(String messageId, long expected) {
        await("等待 messageId=%s 攒够 %d 条死信（重投之后会再失败一次）".formatted(messageId, expected),
                () -> countDeadLetter(messageId) >= expected);
    }

    /** 等到条件成立或超时。超时直接断言失败，把「等什么」写进消息里 —— 否则红的时候只剩一句 timeout。 */
    private void await(String what, BooleanSupplier condition) {
        long deadline = System.currentTimeMillis() + AWAIT_TIMEOUT_MILLIS;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            sleep(200L);
        }
        throw new AssertionError("超时 %d ms：%s".formatted(AWAIT_TIMEOUT_MILLIS, what));
    }

    private void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("等待被中断", ex);
        }
    }

    private void trackRecipient(long recipientId) {
        createdRecipientIds.add(recipientId);
    }

    private void trackMessageId(String messageId) {
        createdMessageIds.add(messageId);
    }

    /**
     * 探活。三个都要通：这个类同时依赖 broker（投递）、MySQL（落库与归档）
     * 与 Redis（去重第一层）。只通一部分会得到最难查的一类红 —— 比如 broker 通了、
     * 库没通，看起来是「消息处理失败」，实际是测试环境没起全。
     */
    @SuppressWarnings("unused")
    static boolean infrastructureReachable() {
        return reachable(KAFKA_HOST, KAFKA_PORT)
                && reachable(MYSQL_HOST, MYSQL_PORT)
                && reachable(MYSQL_HOST, REDIS_PORT);
    }

    private static boolean reachable(String host, String port) {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(host, Integer.parseInt(port)), 500);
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
