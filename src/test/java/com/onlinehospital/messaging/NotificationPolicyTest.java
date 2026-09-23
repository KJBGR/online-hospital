package com.onlinehospital.messaging;

import com.onlinehospital.domain.enums.ConsultationEventType;
import com.onlinehospital.domain.enums.NotificationCategory;
import com.onlinehospital.domain.enums.UserRole;
import com.onlinehospital.messaging.payload.ConsultationNotificationEvent;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.EnumSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 路由表。这是「谁是收件人」的唯一一处实现，生产端的过滤与消费端的收件人推导都走它，
 * 所以它错了整套通知就错了 —— 而且错的方式往往不是报错，是**收件人搞反**（把医生的通知发给患者）
 * 或者**静默不发**（有事件、没通知），两者都不会有任何日志。
 *
 * 因此这里断言的重点不是「函数返回了非空」，而是逐条钉住收件人是谁。
 */
class NotificationPolicyTest {

    /** 决定不通知的两个事件。它们不是「还没做」，是产品决定不做 —— 见类注释。 */
    private static final Set<ConsultationEventType> NOT_NOTIFIED =
            EnumSet.of(ConsultationEventType.MESSAGE_SENT, ConsultationEventType.CREATED);

    private static final Long EVENT_ID = 700L;
    private static final Long CONSULTATION_ID = 42L;
    private static final Long PATIENT_ID = 1001L;
    private static final Long DOCTOR_ID = 2002L;

    @Test
    @DisplayName("除 MESSAGE_SENT 与 CREATED 外，每个事件类型都必须有路由 —— 新增事件类型必须显式做决定")
    void everyEventTypeHasADecision() {
        for (ConsultationEventType type : ConsultationEventType.values()) {
            assertThat(NotificationPolicy.publishable(type))
                    .as("事件 %s 有没有通知是个必须显式做的决定，不能默认落到哪一边", type)
                    .isEqualTo(!NOT_NOTIFIED.contains(type));
        }
    }

    @ParameterizedTest
    @EnumSource(value = ConsultationEventType.class, names = {"MESSAGE_SENT", "CREATED"})
    @DisplayName("决定不通知的两个事件：不投递，也不产生通知")
    void theTwoDeliberateSilences(ConsultationEventType type) {
        assertThat(NotificationPolicy.publishable(type)).isFalse();
        assertThat(NotificationPolicy.route(event(type, Map.of(), PATIENT_ID))).isEmpty();
    }

    @Test
    @DisplayName("ASSIGNED → 通知医生")
    void assignedGoesToTheDoctor() {
        Optional<NotificationPolicy.Recipe> recipe =
                NotificationPolicy.route(event(ConsultationEventType.ASSIGNED, Map.of("doctorId", DOCTOR_ID), null));

        assertThat(recipe).isPresent();
        assertThat(recipe.get().recipientId()).isEqualTo(DOCTOR_ID);
        assertThat(recipe.get().recipientRole()).isEqualTo(UserRole.DOCTOR);
        assertThat(recipe.get().category()).isEqualTo(NotificationCategory.CONSULTATION);
        assertThat(recipe.get().targetType()).isEqualTo(NotificationPolicy.TARGET_CONSULTATION);
        assertThat(recipe.get().targetId()).isEqualTo(CONSULTATION_ID);
    }

    @Test
    @DisplayName("ASSIGNED 时问诊还没有医生 → 不通知（不是插一条收件人为空的通知）")
    void assignedWithoutDoctorNotifiesNobody() {
        // 这条钉的是一个真实的时序：ASSIGNED 事件到达时 doctor_id 可能还没落库。
        // 那时该做的是不发，而不是发一条 recipient_id 为 NULL 的通知 ——
        // 后者会以 NOT NULL 约束失败收场，报出来的错看不出真实原因。
        ConsultationNotificationEvent event = new ConsultationNotificationEvent(
                EVENT_ID, CONSULTATION_ID, PATIENT_ID, null,
                ConsultationEventType.ASSIGNED.name(), Map.of(), null);

        assertThat(NotificationPolicy.route(event)).isEmpty();
    }

    @Test
    @DisplayName("DOCTOR_JOINED → 通知患者")
    void doctorJoinedGoesToThePatient() {
        Optional<NotificationPolicy.Recipe> recipe =
                NotificationPolicy.route(event(ConsultationEventType.DOCTOR_JOINED, Map.of(), DOCTOR_ID));

        assertThat(recipe).isPresent();
        assertThat(recipe.get().recipientId()).isEqualTo(PATIENT_ID);
        assertThat(recipe.get().recipientRole()).isEqualTo(UserRole.PATIENT);
    }

    @Test
    @DisplayName("PRESCRIPTION_ISSUED → 通知患者，跳转目标取处方而不是问诊")
    void prescriptionIssuedGoesToThePatientAndTargetsThePrescription() {
        Optional<NotificationPolicy.Recipe> recipe = NotificationPolicy.route(
                event(ConsultationEventType.PRESCRIPTION_ISSUED, Map.of("prescriptionId", 88L), DOCTOR_ID));

        assertThat(recipe).isPresent();
        assertThat(recipe.get().recipientId()).isEqualTo(PATIENT_ID);
        assertThat(recipe.get().category()).isEqualTo(NotificationCategory.PRESCRIPTION);
        assertThat(recipe.get().targetType()).isEqualTo(NotificationPolicy.TARGET_PRESCRIPTION);
        assertThat(recipe.get().targetId()).isEqualTo(88L);
    }

    @Test
    @DisplayName("REVIEW_DONE 通过 → 通知患者；驳回 → 通知医生（同一条事件，收件人相反）")
    void reviewDoneSplitsByVerdict() {
        Optional<NotificationPolicy.Recipe> approved = NotificationPolicy.route(
                event(ConsultationEventType.REVIEW_DONE, Map.of("approved", true), null));
        Optional<NotificationPolicy.Recipe> rejected = NotificationPolicy.route(
                event(ConsultationEventType.REVIEW_DONE, Map.of("approved", false), null));

        assertThat(approved).isPresent();
        assertThat(approved.get().recipientId()).isEqualTo(PATIENT_ID);
        assertThat(approved.get().recipientRole()).isEqualTo(UserRole.PATIENT);

        assertThat(rejected).isPresent();
        assertThat(rejected.get().recipientId()).isEqualTo(DOCTOR_ID);
        assertThat(rejected.get().recipientRole()).isEqualTo(UserRole.DOCTOR);
    }

    @Test
    @DisplayName("REVIEW_DONE 的 approved 写不出布尔值时，谁也不通知 —— 与事件回放的口径一致")
    void reviewDoneWithoutABooleanVerdictNotifiesNobody() {
        // payload 是 Map<String,Object>，若生产端把布尔写成了字符串，或者干脆漏了这个键，
        // 这里必须拒发。理由是它与 ConsultationEventReplay 对 REVIEW_DONE 的处理同一个口径：
        // 写不出的结论不许当成通过。
        assertThat(NotificationPolicy.route(
                event(ConsultationEventType.REVIEW_DONE, Map.of("approved", "true"), null))).isEmpty();
        assertThat(NotificationPolicy.route(
                event(ConsultationEventType.REVIEW_DONE, Map.of("riskLevel", "LOW"), null))).isEmpty();
        assertThat(NotificationPolicy.route(
                event(ConsultationEventType.REVIEW_DONE, Map.of(), null))).isEmpty();
    }

    @Test
    @DisplayName("CANCELLED → 通知「另一方」：患者取消通知医生，医生取消通知患者")
    void cancelledGoesToTheCounterparty() {
        Optional<NotificationPolicy.Recipe> byPatient =
                NotificationPolicy.route(event(ConsultationEventType.CANCELLED, Map.of(), PATIENT_ID));
        Optional<NotificationPolicy.Recipe> byDoctor =
                NotificationPolicy.route(event(ConsultationEventType.CANCELLED, Map.of(), DOCTOR_ID));

        assertThat(byPatient).isPresent();
        assertThat(byPatient.get().recipientId()).isEqualTo(DOCTOR_ID);
        assertThat(byPatient.get().recipientRole()).isEqualTo(UserRole.DOCTOR);

        assertThat(byDoctor).isPresent();
        assertThat(byDoctor.get().recipientId()).isEqualTo(PATIENT_ID);
        assertThat(byDoctor.get().recipientRole()).isEqualTo(UserRole.PATIENT);
    }

    @Test
    @DisplayName("系统取消（没有操作人）→ 发给患者：系统关掉一张问诊时，患者是最需要知道的那一方")
    void systemCancellationGoesToThePatient() {
        Optional<NotificationPolicy.Recipe> recipe =
                NotificationPolicy.route(event(ConsultationEventType.CANCELLED, Map.of(), null));

        assertThat(recipe).isPresent();
        assertThat(recipe.get().recipientId()).isEqualTo(PATIENT_ID);
    }

    @Test
    @DisplayName("幂等来源是事件 id，不是问诊 id —— 同一张问诊里两张处方过审必须产生两条通知")
    void sourceIsTheEventNotTheConsultation() {
        // 这是本类里最贵的一条断言。如果唯一键退化成 (recipient_id, event_type, consultation_id)，
        // 那么同一张问诊里的第二条 REVIEW_DONE 通知会撞唯一键、被数据库拒掉，
        // 而消费侧的 catch 会把「唯一键冲突」当成「已经通知过了」正常返回 ——
        // 于是第二条通知**静默消失**，日志上一切正常。断言两条 sourceId 不同，
        // 就是在钉住「这个静默消失不可能发生」。
        ConsultationNotificationEvent first = new ConsultationNotificationEvent(
                700L, CONSULTATION_ID, PATIENT_ID, DOCTOR_ID,
                ConsultationEventType.REVIEW_DONE.name(), Map.of("approved", true, "prescriptionId", 88L), null);
        ConsultationNotificationEvent second = new ConsultationNotificationEvent(
                701L, CONSULTATION_ID, PATIENT_ID, DOCTOR_ID,
                ConsultationEventType.REVIEW_DONE.name(), Map.of("approved", true, "prescriptionId", 89L), null);

        Long firstSource = NotificationPolicy.route(first).orElseThrow().sourceId();
        Long secondSource = NotificationPolicy.route(second).orElseThrow().sourceId();

        assertThat(firstSource).isEqualTo(700L);
        assertThat(secondSource).isEqualTo(701L);
        assertThat(firstSource).as("两条通知的幂等键必须不同，否则第二条会被唯一键吞掉")
                .isNotEqualTo(secondSource);
    }

    @Test
    @DisplayName("处方 id 不在 payload 里时，跳转目标为空 —— 不退回问诊 id（跳错地方比跳不动更难发现）")
    void missingPrescriptionIdLeavesTheTargetEmpty() {
        Optional<NotificationPolicy.Recipe> recipe = NotificationPolicy.route(
                event(ConsultationEventType.PRESCRIPTION_ISSUED, Map.of("itemCount", 2), DOCTOR_ID));

        assertThat(recipe).isPresent();
        assertThat(recipe.get().targetId()).isNull();
        assertThat(recipe.get().targetType()).isEqualTo(NotificationPolicy.TARGET_PRESCRIPTION);
    }

    @Test
    @DisplayName("不认识的事件类型当失败处理，不当成「不通知」—— 那是生产者与消费者版本不一致")
    void unknownEventTypeFailsLoudly() {
        ConsultationNotificationEvent event = new ConsultationNotificationEvent(
                EVENT_ID, CONSULTATION_ID, PATIENT_ID, DOCTOR_ID, "SOMETHING_NEW", Map.of(), null);

        assertThatThrownBy(() -> NotificationPolicy.route(event))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("SOMETHING_NEW");
    }

    private static ConsultationNotificationEvent event(ConsultationEventType type,
                                                       Map<String, Object> payload,
                                                       Long actorId) {
        return new ConsultationNotificationEvent(EVENT_ID, CONSULTATION_ID, PATIENT_ID, DOCTOR_ID,
                type.name(), payload, actorId);
    }
}
