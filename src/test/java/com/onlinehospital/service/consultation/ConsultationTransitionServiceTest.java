package com.onlinehospital.service.consultation;

import com.onlinehospital.common.BizException;
import com.onlinehospital.common.ErrorCode;
import com.onlinehospital.domain.entity.Consultation;
import com.onlinehospital.domain.entity.ConsultationEvent;
import com.onlinehospital.domain.enums.ConsultationEventType;
import com.onlinehospital.domain.enums.ConsultationStatus;
import com.onlinehospital.domain.enums.UserRole;
import com.onlinehospital.repository.ConsultationEventRepository;
import com.onlinehospital.messaging.EventPublisher;
import com.onlinehospital.repository.ConsultationRepository;
import com.onlinehospital.security.CurrentUser;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 状态迁移的写侧。要钉住的性质：
 *   1. 非法迁移在**碰数据库之前**就被拒（不是靠 CAS 兜）
 *   2. CAS 没赢就绝不追加事件 —— 否则事件流里会多出一条没发生过的迁移
 *   3. CAS 排在追加之前（失败时不留「引用了不存在迁移」的事件）
 *   4. 投影与事件同事务（这里用「都在同一个方法里被调用」近似，
 *      真正的原子性由 @Transactional 保证，单测覆盖不到）
 */
@ExtendWith(MockitoExtension.class)
class ConsultationTransitionServiceTest {

    private static final Long CID = 42L;

    @Mock
    private ConsultationRepository consultationRepository;
    @Mock
    private ConsultationEventRepository eventRepository;
    @Mock
    private EventPublisher eventPublisher;

    private ConsultationTransitionService service;

    @BeforeEach
    void setUp() {
        service = new ConsultationTransitionService(consultationRepository, eventRepository, eventPublisher);
    }

    @Test
    @DisplayName("合法迁移：CAS 带正确的 (status, seq) 推进，事件用新 seq 追加")
    void applyHappyPath() {
        givenConsultation(ConsultationStatus.CREATED, 0L);
        when(consultationRepository.compareAndSetStatusAndSeq(
                eq(CID), eq(ConsultationStatus.CREATED), eq(ConsultationStatus.WAITING),
                eq(0L), eq(1L), any(), any())).thenReturn(1);

        ConsultationTransitionService.TransitionResult result = service.apply(
                CID, ConsultationEventType.ASSIGNED, Map.of("doctorId", 9), actor());

        assertThat(result.from()).isEqualTo(ConsultationStatus.CREATED);
        assertThat(result.to()).isEqualTo(ConsultationStatus.WAITING);
        assertThat(result.seq()).isEqualTo(1L);
        assertThat(result.changedStatus()).isTrue();

        ArgumentCaptor<ConsultationEvent> captor = ArgumentCaptor.forClass(ConsultationEvent.class);
        verify(eventRepository).save(captor.capture());
        assertThat(captor.getValue().getSeq()).isEqualTo(1L);
        assertThat(captor.getValue().getEventType()).isEqualTo(ConsultationEventType.ASSIGNED);
        assertThat(captor.getValue().getActorId()).isEqualTo(7L);
        assertThat(captor.getValue().getActorRole()).isEqualTo(UserRole.DOCTOR);
    }

    @Test
    @DisplayName("创世：creates 出的问诊补一条 seq=1 的 CREATED 事件（状态不变，只推进 seq）")
    void genesisEventIsRecordedAtBirth() {
        givenConsultation(ConsultationStatus.CREATED, 0L);
        when(consultationRepository.compareAndSetStatusAndSeq(
                eq(CID), eq(ConsultationStatus.CREATED), eq(ConsultationStatus.CREATED),
                eq(0L), eq(1L), any(), any())).thenReturn(1);

        ConsultationTransitionService.TransitionResult result =
                service.apply(CID, ConsultationEventType.CREATED, Map.of("appointmentId", 5), actor());

        assertThat(result.changedStatus()).isFalse();
        assertThat(result.seq()).isEqualTo(1L);

        ArgumentCaptor<ConsultationEvent> captor = ArgumentCaptor.forClass(ConsultationEvent.class);
        verify(eventRepository).save(captor.capture());
        assertThat(captor.getValue().getEventType()).isEqualTo(ConsultationEventType.CREATED);
        assertThat(captor.getValue().getSeq()).isEqualTo(1L);
    }

    @Test
    @DisplayName("创世只能发生一次 —— 第二次落在自迁移禁令上被拒")
    void genesisHappensOnlyOnce() {
        givenConsultation(ConsultationStatus.CREATED, 1L);

        assertThatThrownBy(() -> service.apply(CID, ConsultationEventType.CREATED, Map.of(), actor()))
                .isInstanceOf(BizException.class)
                .extracting(ex -> ((BizException) ex).errorCode())
                .isEqualTo(ErrorCode.ILLEGAL_STATE_TRANSITION);

        verify(eventRepository, never()).save(any());
    }

    @Test
    @DisplayName("CREATED 事件不能拿来把问诊倒退回出生状态")
    void createdEventCannotRollBackToBirth() {
        givenConsultation(ConsultationStatus.WAITING, 3L);

        assertThatThrownBy(() -> service.apply(CID, ConsultationEventType.CREATED, Map.of(), actor()))
                .isInstanceOf(BizException.class)
                .extracting(ex -> ((BizException) ex).errorCode())
                .isEqualTo(ErrorCode.ILLEGAL_STATE_TRANSITION);

        verify(consultationRepository, never()).compareAndSetStatusAndSeq(any(), any(), any(), anyLong(), anyLong(), any(), any());
    }

    @Test
    @DisplayName("CAS 必须排在追加事件之前 —— 否则失败时会留下引用了不存在迁移的事件")
    void casRunsBeforeEventAppend() {
        givenConsultation(ConsultationStatus.CREATED, 0L);
        when(consultationRepository.compareAndSetStatusAndSeq(any(), any(), any(), anyLong(), anyLong(), any(), any()))
                .thenReturn(1);

        service.apply(CID, ConsultationEventType.ASSIGNED, Map.of(), actor());

        InOrder inOrder = inOrder(consultationRepository, eventRepository);
        inOrder.verify(consultationRepository)
                .compareAndSetStatusAndSeq(any(), any(), any(), anyLong(), anyLong(), any(), any());
        inOrder.verify(eventRepository).save(any());
    }

    @Test
    @DisplayName("非法迁移：在碰数据库之前就拒掉")
    void illegalTransitionIsRejectedBeforeTouchingTheDatabase() {
        givenConsultation(ConsultationStatus.CREATED, 3L);

        // CREATED 不能直接 FINISHED
        assertThatThrownBy(() -> service.apply(CID, ConsultationEventType.FINISHED, Map.of(), actor()))
                .isInstanceOf(BizException.class)
                .extracting(ex -> ((BizException) ex).errorCode())
                .isEqualTo(ErrorCode.ILLEGAL_STATE_TRANSITION);

        verify(consultationRepository, never()).compareAndSetStatusAndSeq(any(), any(), any(), anyLong(), anyLong(), any(), any());
        verify(eventRepository, never()).save(any());
    }

    @Test
    @DisplayName("重复提交：状态已是终态时再迁移，被状态机挡住而不是靠 CAS 兜")
    void duplicateSubmissionIsCaughtByTheStateMachine() {
        givenConsultation(ConsultationStatus.IN_PROGRESS, 3L);

        // 医生连点两次「接诊」的第二次
        assertThatThrownBy(() -> service.apply(CID, ConsultationEventType.DOCTOR_JOINED, Map.of(), actor()))
                .isInstanceOf(BizException.class);

        verify(consultationRepository, never()).compareAndSetStatusAndSeq(any(), any(), any(), anyLong(), anyLong(), any(), any());
    }

    @Test
    @DisplayName("CAS 没赢：抛并发冲突，且绝不追加事件")
    void losingTheCasAppendsNothing() {
        givenConsultation(ConsultationStatus.CREATED, 0L);
        when(consultationRepository.compareAndSetStatusAndSeq(any(), any(), any(), anyLong(), anyLong(), any(), any()))
                .thenReturn(0);

        assertThatThrownBy(() -> service.apply(CID, ConsultationEventType.ASSIGNED, Map.of(), actor()))
                .isInstanceOf(BizException.class)
                .extracting(ex -> ((BizException) ex).errorCode())
                .isEqualTo(ErrorCode.CONCURRENT_MODIFICATION);

        verify(eventRepository, never()).save(any());
    }

    @Test
    @DisplayName("发言：状态不变但仍追加事件，seq 照常推进")
    void messageAppendsEventWithoutChangingStatus() {
        givenConsultation(ConsultationStatus.IN_PROGRESS, 4L);
        when(consultationRepository.compareAndSetStatusAndSeq(
                eq(CID), eq(ConsultationStatus.IN_PROGRESS), eq(ConsultationStatus.IN_PROGRESS),
                eq(4L), eq(5L), any(), any())).thenReturn(1);

        ConsultationTransitionService.TransitionResult result = service.apply(
                CID, ConsultationEventType.MESSAGE_SENT, Map.of("text", "您好"), actor());

        assertThat(result.changedStatus()).isFalse();
        assertThat(result.seq()).isEqualTo(5L);
        verify(eventRepository).save(any());
    }

    @Test
    @DisplayName("已结束的问诊不接受新消息 —— 否则消息灌进去了而状态看不出任何异常")
    void finishedConsultationRejectsMessages() {
        givenConsultation(ConsultationStatus.FINISHED, 6L);

        assertThatThrownBy(() -> service.apply(CID, ConsultationEventType.MESSAGE_SENT, Map.of(), actor()))
                .isInstanceOf(BizException.class)
                .extracting(ex -> ((BizException) ex).errorCode())
                .isEqualTo(ErrorCode.ILLEGAL_STATE_TRANSITION);

        verify(eventRepository, never()).save(any());
    }

    @Test
    @DisplayName("payload 为 null 时落空 Map，绝不把 NULL 写进 NOT NULL 列")
    void nullPayloadBecomesEmptyMap() {
        givenConsultation(ConsultationStatus.CREATED, 0L);
        when(consultationRepository.compareAndSetStatusAndSeq(any(), any(), any(), anyLong(), anyLong(), any(), any()))
                .thenReturn(1);

        service.apply(CID, ConsultationEventType.ASSIGNED, null, actor());

        ArgumentCaptor<ConsultationEvent> captor = ArgumentCaptor.forClass(ConsultationEvent.class);
        verify(eventRepository).save(captor.capture());
        assertThat(captor.getValue().getPayload()).isNotNull().isEmpty();
    }

    @Test
    @DisplayName("系统事件（超时关闭等）：actor 为 null 时落 NULL，不伪造一个用户")
    void systemEventsHaveNoActor() {
        givenConsultation(ConsultationStatus.WAITING, 2L);
        when(consultationRepository.compareAndSetStatusAndSeq(any(), any(), any(), anyLong(), anyLong(), any(), any()))
                .thenReturn(1);

        service.apply(CID, ConsultationEventType.CANCELLED, Map.of("reason", "timeout"), null);

        ArgumentCaptor<ConsultationEvent> captor = ArgumentCaptor.forClass(ConsultationEvent.class);
        verify(eventRepository).save(captor.capture());
        assertThat(captor.getValue().getActorId()).isNull();
        assertThat(captor.getValue().getActorRole()).isNull();
    }

    @Test
    @DisplayName("问诊不存在：NOT_FOUND")
    void missingConsultation() {
        when(consultationRepository.findById(CID)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.apply(CID, ConsultationEventType.ASSIGNED, Map.of(), actor()))
                .isInstanceOf(BizException.class)
                .extracting(ex -> ((BizException) ex).errorCode())
                .isEqualTo(ErrorCode.NOT_FOUND);
    }

    @Test
    @DisplayName("对账：投影与重算一致")
    void projectionCheckConsistent() {
        givenConsultation(ConsultationStatus.IN_PROGRESS, 3L);
        when(eventRepository.findByConsultationIdOrderBySeqAsc(CID)).thenReturn(List.of(
                event(1, ConsultationEventType.CREATED),
                event(2, ConsultationEventType.ASSIGNED),
                event(3, ConsultationEventType.DOCTOR_JOINED)));

        assertThat(service.verifyProjection(CID).consistent()).isTrue();
    }

    @Test
    @DisplayName("对账：投影被绕过事件直接改了 → 不一致，且不自动修复")
    void projectionCheckDetectsDivergence() {
        // 投影说已结束，事件流只走到 IN_PROGRESS
        givenConsultation(ConsultationStatus.FINISHED, 3L);
        when(eventRepository.findByConsultationIdOrderBySeqAsc(CID)).thenReturn(List.of(
                event(1, ConsultationEventType.CREATED),
                event(2, ConsultationEventType.ASSIGNED),
                event(3, ConsultationEventType.DOCTOR_JOINED)));

        ConsultationTransitionService.ProjectionCheck check = service.verifyProjection(CID);

        assertThat(check.consistent()).isFalse();
        assertThat(check.projected()).isEqualTo(ConsultationStatus.FINISHED);
        assertThat(check.replayed()).isEqualTo(ConsultationStatus.IN_PROGRESS);
        assertThat(check.reason()).contains("不一致");
        // 不修复：不一致有两种相反成因（投影被绕过 / 事件丢了），自动修会把错的固化
        verify(consultationRepository, never()).compareAndSetStatusAndSeq(any(), any(), any(), anyLong(), anyLong(), any(), any());
    }

    @Test
    @DisplayName("对账：事件流本身有缺口 → 不一致，原因带出来")
    void projectionCheckDetectsBrokenEventStream() {
        givenConsultation(ConsultationStatus.IN_PROGRESS, 3L);
        when(eventRepository.findByConsultationIdOrderBySeqAsc(CID)).thenReturn(List.of(
                event(1, ConsultationEventType.CREATED),
                event(3, ConsultationEventType.DOCTOR_JOINED)));   // seq=2 丢了

        ConsultationTransitionService.ProjectionCheck check = service.verifyProjection(CID);

        assertThat(check.consistent()).isFalse();
        assertThat(check.reason()).contains("序号不连续");
    }

    @Test
    @DisplayName("接诊：只有进入 IN_PROGRESS 才给 startedAt，且它与事件 occurredAt 是同一时刻")
    void enteringInProgressStampsStartedAt() {
        givenConsultation(ConsultationStatus.WAITING, 1L);
        when(consultationRepository.compareAndSetStatusAndSeq(any(), any(), any(), anyLong(), anyLong(), any(), any()))
                .thenReturn(1);

        LocalDateTime before = LocalDateTime.now();
        service.apply(CID, ConsultationEventType.DOCTOR_JOINED, Map.of(), actor());
        LocalDateTime after = LocalDateTime.now();

        ArgumentCaptor<LocalDateTime> startedCaptor = ArgumentCaptor.forClass(LocalDateTime.class);
        verify(consultationRepository).compareAndSetStatusAndSeq(
                eq(CID), eq(ConsultationStatus.WAITING), eq(ConsultationStatus.IN_PROGRESS),
                eq(1L), eq(2L), startedCaptor.capture(), isNull());

        ArgumentCaptor<ConsultationEvent> eventCaptor = ArgumentCaptor.forClass(ConsultationEvent.class);
        verify(eventRepository).save(eventCaptor.capture());

        assertThat(startedCaptor.getValue()).as("startedAt 该是本次迁移的时刻").isBetween(before, after);
        // 这条是「投影与事件同事务」之外的第二条一致性：写侧本可以各取一次系统时间，
        // 那样对账时会在毫秒级上看到两条链路的时刻不一致，且永远复现不了。
        assertThat(eventCaptor.getValue().getOccurredAt())
                .as("投影上的 startedAt 与事件上的 occurredAt 必须来自同一个 now")
                .isEqualTo(startedCaptor.getValue());
    }

    @Test
    @DisplayName("审方通过结束问诊：给 finishedAt，而 startedAt 传 null（不覆盖第一次接诊时刻）")
    void finishingStampsFinishedAtAndLeavesStartedAtAlone() {
        givenConsultation(ConsultationStatus.PENDING_REVIEW, 5L);
        when(consultationRepository.compareAndSetStatusAndSeq(any(), any(), any(), anyLong(), anyLong(), any(), any()))
                .thenReturn(1);

        service.apply(CID, ConsultationEventType.FINISHED, Map.of(), actor());

        ArgumentCaptor<LocalDateTime> finishedCaptor = ArgumentCaptor.forClass(LocalDateTime.class);
        verify(consultationRepository).compareAndSetStatusAndSeq(
                eq(CID), eq(ConsultationStatus.PENDING_REVIEW), eq(ConsultationStatus.FINISHED),
                eq(5L), eq(6L), isNull(), finishedCaptor.capture());

        assertThat(finishedCaptor.getValue()).isNotNull();
    }

    @Test
    @DisplayName("开方与发言：两个时间戳都传 null，交给 SQL 的 COALESCE 保原值")
    void transitionsThatTouchNoTimestampPassNull() {
        givenConsultation(ConsultationStatus.IN_PROGRESS, 4L);
        when(consultationRepository.compareAndSetStatusAndSeq(any(), any(), any(), anyLong(), anyLong(), any(), any()))
                .thenReturn(1);

        // PENDING_REVIEW 是「等审方」，既不是问诊开始也不是结束；
        // 若这里也顺手盖上 startedAt，IN_PROGRESS 的第一次时刻就会被改方的往返冲掉。
        service.apply(CID, ConsultationEventType.PRESCRIPTION_ISSUED, Map.of(), actor());

        verify(consultationRepository).compareAndSetStatusAndSeq(
                eq(CID), eq(ConsultationStatus.IN_PROGRESS), eq(ConsultationStatus.PENDING_REVIEW),
                eq(4L), eq(5L), isNull(), isNull());
    }

    private void givenConsultation(ConsultationStatus status, long lastSeq) {
        Consultation consultation = new Consultation();
        consultation.setId(CID);
        consultation.setStatus(status);
        consultation.setLastSeq(lastSeq);
        when(consultationRepository.findById(CID)).thenReturn(Optional.of(consultation));
    }

    private static CurrentUser actor() {
        return new CurrentUser(7L, UserRole.DOCTOR);
    }

    private static ConsultationEvent event(long seq, ConsultationEventType type) {
        ConsultationEvent event = new ConsultationEvent();
        event.setConsultationId(CID);
        event.setSeq(seq);
        event.setEventType(type);
        event.setPayload(Map.of());
        return event;
    }
}
