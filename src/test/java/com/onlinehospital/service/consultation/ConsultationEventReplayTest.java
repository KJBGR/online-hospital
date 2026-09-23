package com.onlinehospital.service.consultation;

import com.onlinehospital.domain.entity.ConsultationEvent;
import com.onlinehospital.domain.enums.ConsultationEventType;
import com.onlinehospital.domain.enums.ConsultationStatus;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 事件 → 状态的重算规则。
 *
 * 这一层是纯函数，所以可以穷举 —— 事件溯源里最贵的一类 bug 是
 * 「投影和重算一起错」，两边都错时对账也看不出问题，只能靠这里逐条钉死。
 */
class ConsultationEventReplayTest {

    @Test
    @DisplayName("每个改状态的事件各自把状态推到哪")
    void eachEventMapsToItsStatus() {
        assertThat(status(CREATED)).contains(ConsultationStatus.CREATED);
        assertThat(status(ASSIGNED)).contains(ConsultationStatus.WAITING);
        assertThat(status(DOCTOR_JOINED)).contains(ConsultationStatus.IN_PROGRESS);
        assertThat(status(PRESCRIPTION_ISSUED)).contains(ConsultationStatus.PENDING_REVIEW);
        assertThat(status(FINISHED)).contains(ConsultationStatus.FINISHED);
        assertThat(status(CANCELLED)).contains(ConsultationStatus.CANCELLED);
    }

    @Test
    @DisplayName("发言不改变状态")
    void messageSentDoesNotChangeStatus() {
        assertThat(status(MESSAGE_SENT)).isEmpty();
    }

    @Test
    @DisplayName("审方通过 → FINISHED；不通过 → 打回 IN_PROGRESS")
    void reviewOutcomeDecidesTheTarget() {
        assertThat(ConsultationEventReplay.statusAfter(REVIEW_DONE, Map.of("approved", true)))
                .contains(ConsultationStatus.FINISHED);
        assertThat(ConsultationEventReplay.statusAfter(REVIEW_DONE, Map.of("approved", false)))
                .contains(ConsultationStatus.IN_PROGRESS);
    }

    @Test
    @DisplayName("审方结论缺失或类型不对一律当未通过 —— 这个方向的错误代价小得多")
    void reviewDefaultsToTheSafeDirection() {
        // 判成未通过只是打回让医生重提；判成通过会把一个从未被批准的处方推到已结束
        assertThat(ConsultationEventReplay.statusAfter(REVIEW_DONE, Map.of()))
                .contains(ConsultationStatus.IN_PROGRESS);
        assertThat(ConsultationEventReplay.statusAfter(REVIEW_DONE, null))
                .contains(ConsultationStatus.IN_PROGRESS);
        // 字符串 "true" 不算通过：payload 来自 JSON，类型漂移是常态
        assertThat(ConsultationEventReplay.statusAfter(REVIEW_DONE, Map.of("approved", "true")))
                .contains(ConsultationStatus.IN_PROGRESS);
        assertThat(ConsultationEventReplay.statusAfter(REVIEW_DONE, Map.of("approved", 1)))
                .contains(ConsultationStatus.IN_PROGRESS);
    }

    @Test
    @DisplayName("完整流程重算出终态，seq 与事件条数都对得上")
    void replayFullHappyPath() {
        // 终态由 REVIEW_DONE(approved=true) 达成，后面**不再**追加 FINISHED ——
        // 那是 FINISHED → FINISHED 的自迁移，状态机禁止，写侧压根产生不出来
        ConsultationEventReplay.ReplayedState state = ConsultationEventReplay.replay(List.of(
                event(1, CREATED),
                event(2, ASSIGNED),
                event(3, DOCTOR_JOINED),
                event(4, MESSAGE_SENT),
                event(5, PRESCRIPTION_ISSUED),
                event(6, REVIEW_DONE, Map.of("approved", true))));

        assertThat(state.status()).isEqualTo(ConsultationStatus.FINISHED);
        assertThat(state.lastSeq()).isEqualTo(6);
        assertThat(state.eventCount()).isEqualTo(6);
    }

    @Test
    @DisplayName("FINISHED 事件只在 PENDING_REVIEW 上合法 —— 别处都是自迁移或跳跃")
    void finishEventIsOnlyLegalFromPendingReview() {
        // 超时关闭 / 医生主动结束：审方中直接关掉，这条是合法的
        ConsultationEventReplay.ReplayedState state = ConsultationEventReplay.replay(List.of(
                event(1, CREATED),
                event(2, ASSIGNED),
                event(3, DOCTOR_JOINED),
                event(4, PRESCRIPTION_ISSUED),
                event(5, FINISHED)));

        assertThat(state.status()).isEqualTo(ConsultationStatus.FINISHED);

        // 已结束再发一条 FINISHED：自迁移，禁止
        assertThatThrownBy(() -> ConsultationEventReplay.replay(List.of(
                event(1, CREATED),
                event(2, ASSIGNED),
                event(3, DOCTOR_JOINED),
                event(4, PRESCRIPTION_ISSUED),
                event(5, REVIEW_DONE, Map.of("approved", true)),
                event(6, FINISHED))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("事件流非法");
    }

    @Test
    @DisplayName("发言事件不改状态但计入 seq —— 它也是流里的一段")
    void replayCountsNonStateEvents() {
        ConsultationEventReplay.ReplayedState state = ConsultationEventReplay.replay(List.of(
                event(1, CREATED),
                event(2, ASSIGNED),
                event(3, DOCTOR_JOINED),
                event(4, MESSAGE_SENT),
                event(5, MESSAGE_SENT)));

        assertThat(state.status()).isEqualTo(ConsultationStatus.IN_PROGRESS);
        assertThat(state.lastSeq()).isEqualTo(5);
    }

    @Test
    @DisplayName("空事件流：没有状态，seq 为 0")
    void replayEmptyStream() {
        ConsultationEventReplay.ReplayedState state = ConsultationEventReplay.replay(List.of());

        assertThat(state.status()).isNull();
        assertThat(state.lastSeq()).isZero();
        assertThat(state.eventCount()).isZero();
    }

    @Test
    @DisplayName("seq 有缺口：直接抛，不给出一个看起来合理的状态")
    void replayRejectsGap() {
        List<ConsultationEvent> events = List.of(
                event(1, CREATED),
                event(3, ASSIGNED));   // 2 丢了

        assertThatThrownBy(() -> ConsultationEventReplay.replay(events))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("序号不连续");
    }

    @Test
    @DisplayName("事件流起点不是 CREATED：直接抛")
    void replayRejectsWrongStart() {
        assertThatThrownBy(() -> ConsultationEventReplay.replay(List.of(event(1, DOCTOR_JOINED))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("第一个改状态事件");
    }

    @Test
    @DisplayName("事件流里有状态机不允许的跳跃：直接抛（这条比状态对不上更严重）")
    void replayRejectsIllegalJump() {
        List<ConsultationEvent> events = List.of(
                event(1, CREATED),
                event(2, FINISHED));   // 不能跳过 WAITING/IN_PROGRESS/审方

        assertThatThrownBy(() -> ConsultationEventReplay.replay(events))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("事件流非法");
    }

    private java.util.Optional<ConsultationStatus> status(ConsultationEventType type) {
        return ConsultationEventReplay.statusAfter(type, Map.of());
    }

    private static final ConsultationEventType CREATED = ConsultationEventType.CREATED;
    private static final ConsultationEventType ASSIGNED = ConsultationEventType.ASSIGNED;
    private static final ConsultationEventType DOCTOR_JOINED = ConsultationEventType.DOCTOR_JOINED;
    private static final ConsultationEventType MESSAGE_SENT = ConsultationEventType.MESSAGE_SENT;
    private static final ConsultationEventType PRESCRIPTION_ISSUED = ConsultationEventType.PRESCRIPTION_ISSUED;
    private static final ConsultationEventType REVIEW_DONE = ConsultationEventType.REVIEW_DONE;
    private static final ConsultationEventType FINISHED = ConsultationEventType.FINISHED;
    private static final ConsultationEventType CANCELLED = ConsultationEventType.CANCELLED;

    private static ConsultationEvent event(long seq, ConsultationEventType type, Map<String, Object> payload) {
        ConsultationEvent event = new ConsultationEvent();
        event.setConsultationId(1L);
        event.setSeq(seq);
        event.setEventType(type);
        event.setPayload(payload);
        return event;
    }

    private static ConsultationEvent event(long seq, ConsultationEventType type) {
        return event(seq, type, Map.of());
    }
}
