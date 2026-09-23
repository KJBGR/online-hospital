package com.onlinehospital.service.consultation;

import com.onlinehospital.common.BizException;
import com.onlinehospital.common.ErrorCode;
import com.onlinehospital.domain.entity.Consultation;
import com.onlinehospital.domain.entity.ConsultationEvent;
import com.onlinehospital.domain.enums.ConsultationEventType;
import com.onlinehospital.domain.enums.ConsultationStatus;
import com.onlinehospital.messaging.EventPublisher;
import com.onlinehospital.messaging.KafkaTopics;
import com.onlinehospital.messaging.NotificationPolicy;
import com.onlinehospital.messaging.payload.ConsultationNotificationEvent;
import com.onlinehospital.repository.ConsultationEventRepository;
import com.onlinehospital.repository.ConsultationRepository;
import com.onlinehospital.security.CurrentUser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 问诊状态迁移。系统里唯一一个改 {@code consultation.status} 的地方。
 *
 * <b>入口只有一个，而且收的是「发生了什么」而不是「改成什么」</b>：
 * {@link #apply} 拿的是事件类型，目标状态由
 * {@link ConsultationEventReplay#statusAfter} 推出来。
 * 之所以不设计成 {@code transition(id, WAITING, ASSIGNED)} 这种双参数形式 ——
 * 那样调用方可以传 (WAITING, CANCELLED) 这种自相矛盾的组合，
 * 而「一个迁移对应一条事件」这个不变式就只能靠约定维持。
 * 现在它由类型系统维持：说不出一对不匹配的东西。
 *
 * 投影与事件**同事务**落库，且 CAS 排在追加之前（见 {@link #apply} 里的顺序说明）。
 *
 * 唯一一处不对应「迁移」的事件是 {@link ConsultationEventType#CREATED}：它是问诊的出生记录，
 * 只在 {@code lastSeq == 0} 时被接受一次，详见 {@link #apply} 里的 genesis 分支。
 */
@Service
public class ConsultationTransitionService {

    private static final Logger log = LoggerFactory.getLogger(ConsultationTransitionService.class);

    /** 一次迁移的结果 */
    public record TransitionResult(Long consultationId,
                                   ConsultationStatus from,
                                   ConsultationStatus to,
                                   ConsultationEventType eventType,
                                   long seq) {
        /** 只追加事件、没改状态（如发言） */
        public boolean changedStatus() {
            return from != to;
        }
    }

    /** 投影与事件重算的比对结果 */
    public record ProjectionCheck(Long consultationId,
                                  boolean consistent,
                                  ConsultationStatus projected,
                                  ConsultationStatus replayed,
                                  long projectedSeq,
                                  long replayedSeq,
                                  String reason) {
    }

    private final ConsultationRepository consultationRepository;
    private final ConsultationEventRepository eventRepository;
    private final EventPublisher eventPublisher;

    public ConsultationTransitionService(ConsultationRepository consultationRepository,
                                         ConsultationEventRepository eventRepository,
                                         EventPublisher eventPublisher) {
        this.consultationRepository = consultationRepository;
        this.eventRepository = eventRepository;
        this.eventPublisher = eventPublisher;
    }

    /**
     * 施加一个事件：校验迁移合法性 → CAS 推进状态与 seq → 追加事件。
     *
     * @param payload 事件携带的数据，可为 null（存空 Map，列是 NOT NULL）
     * @param actor   操作人；系统自动产生的事件（超时关闭等）传 null，落库为 NULL 而不是伪造一个用户
     */
    @Transactional
    public TransitionResult apply(Long consultationId,
                                  ConsultationEventType eventType,
                                  Map<String, Object> payload,
                                  CurrentUser actor) {
        Map<String, Object> safePayload = payload == null ? Map.of() : payload;

        Consultation consultation = consultationRepository.findById(consultationId)
                .orElseThrow(() -> new BizException(ErrorCode.NOT_FOUND, "问诊不存在"));

        ConsultationStatus current = consultation.getStatus();
        long expectedSeq = consultation.getLastSeq();
        long nextSeq = expectedSeq + 1;
        Optional<ConsultationStatus> derived = ConsultationEventReplay.statusAfter(eventType, safePayload);

        // 创世不算一次迁移：问诊行插入时状态就写成了 CREATED，此时事件流是空的，
        // 所以「CREATED 不能迁移到 CREATED」这条自迁移禁令在这里不适用 ——
        // 照搬的话就永远写不出第一条事件，而 replay 又要求事件流必须从 CREATED 开头，
        // 结果每条问诊的对账都是「事件流起点非法」。
        //
        // 判据收紧到 lastSeq == 0：重复调用时 lastSeq 已是 1，落到下面的自迁移分支被正常拒掉。
        boolean genesis = eventType == ConsultationEventType.CREATED
                && current == ConsultationStatus.CREATED
                && expectedSeq == 0L;

        if (!genesis) {
            if (derived.isPresent()) {
                if (!current.canTransitionTo(derived.get())) {
                    // 最常见的触发场景不是并发，是重复提交：医生连点两次「接诊」，
                    // 第二次进来时状态已经是 IN_PROGRESS，而自迁移是明确禁止的。
                    throw new BizException(ErrorCode.ILLEGAL_STATE_TRANSITION,
                            String.format("问诊当前为 %s，不允许因 %s 迁移到 %s", current, eventType, derived.get()));
                }
            } else if (!current.acceptsMessages()) {
                // 不改状态的事件（发言）只在这个状态下有意义。
                // 不挡住的话，已结束的问诊还能继续往里灌消息，而状态看不出任何异常。
                throw new BizException(ErrorCode.ILLEGAL_STATE_TRANSITION,
                        String.format("问诊当前为 %s，不接受新消息", current));
            }
        }

        ConsultationStatus target = derived.orElse(current);

        // 时间戳只在「迁移到」这两个状态时给出，其余情况传 null 交给 SQL 的 COALESCE 保留原值。
        // IN_PROGRESS 是可以被到达两次的（审方打回），COALESCE 保证 startedAt 记的是第一次；
        // 否则「问诊时长」会被一次改方重置。
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime startedAt = target == ConsultationStatus.IN_PROGRESS ? now : null;
        LocalDateTime finishedAt = target == ConsultationStatus.FINISHED ? now : null;

        // ---- 顺序要求：CAS 必须在 save 之前 ----
        // 这个 @Modifying 带了 flushAutomatically，会先把持久化上下文里待写的东西刷出去。
        // 若先 save 事件，刷出的 INSERT 会排在 UPDATE 前面 —— 事件先落库，CAS 才失败回滚。
        // 结果虽然一样（同事务，回滚一起没），但失败时事件表里会短暂出现一条
        // 「引用了不存在的状态迁移」的记录，排查时会被带偏。先 CAS 就没有这个窗口。
        int affected = consultationRepository.compareAndSetStatusAndSeq(
                consultationId, current, target, expectedSeq, nextSeq, startedAt, finishedAt);
        if (affected == 0) {
            // CAS 用的是 (status, last_seq) 而不是 version：seq 和状态必须在同一条 UPDATE 里推进，
            // 分开写会留下「状态改了 seq 没动」的中间态，而读侧按 seq 定位事件，会因此漏回放或重复回放。
            throw new BizException(ErrorCode.CONCURRENT_MODIFICATION,
                    "问诊状态已被其他请求修改，请刷新后重试");
        }

        ConsultationEvent event = new ConsultationEvent();
        event.setConsultationId(consultationId);
        event.setSeq(nextSeq);
        event.setEventType(eventType);
        event.setPayload(safePayload);
        event.setActorId(actor == null ? null : actor.userId());
        event.setActorRole(actor == null ? null : actor.role());
        // occurred_at 与 created_at 分开：补录历史事件时业务时间与写入时间会不同。
        // 复用同一个 now，保证「投影上的时间戳」与「事件上的业务时间」是同一个时刻，
        // 不然两条链路各取一次系统时间，对账时会看到毫秒级的不一致。
        event.setOccurredAt(now);
        eventRepository.save(event);

        // 事件行落盘之后才谈得上「有东西可以通知」—— 通知的幂等键就是这条事件的 id。
        publishNotificationAfterCommit(event, consultation, actor);

        log.info("问诊迁移 consultationId={} {} -> {} 事件={} seq={}",
                consultationId, current, target, eventType, nextSeq);
        return new TransitionResult(consultationId, current, target, eventType, nextSeq);
    }

    /**
     * 把这次事件投到通知 topic —— <b>注册在事务提交之后</b>。
     *
     * 这是全仓库唯一一处投递问诊通知的地方，故意放在这里而不是各个调用方：
     * {@link #apply} 是所有状态迁移的必经之路，放这儿就自动覆盖了发起、接诊、取消、审方结论
     * 全部路径。放到调用方则要改六处，而其中任何一处漏掉都表现为「某个动作没有通知」，
     * 那种 bug 不会有人报，只会被当成产品设计。
     *
     * <b>为什么必须 afterCommit：</b>在事务里投递的话，投出去的消息可能对应一次
     * 最终回滚的迁移 —— 消费侧读不到那张问诊、或者读到一个已经被改回去的状态，
     * 于是发出一条描述从未发生之事的通知。这类「幽灵通知」撤不回来。
     * 先提交再投递，最坏情况是提交成功但投递失败（少一条通知），那是可接受的坏方向。
     */
    private void publishNotificationAfterCommit(ConsultationEvent event,
                                                Consultation consultation,
                                                CurrentUser actor) {
        ConsultationEventType eventType = event.getEventType();
        if (!NotificationPolicy.publishable(eventType)) {
            // MESSAGE_SENT / CREATED：决定不通知，不是漏了。见 NotificationPolicy 的类注释。
            return;
        }
        if (event.getId() == null) {
            // save 之后 id 仍为空说明这条事件没有真的写进去。此时发通知是错的 ——
            // notification.source_id 是 NOT NULL，消费侧插不进去，只会产出死信。
            log.error("事件没有主键，跳过通知投递 consultationId={} 事件={}",
                    consultation.getId(), eventType);
            return;
        }

        ConsultationNotificationEvent payload = new ConsultationNotificationEvent(
                event.getId(),
                consultation.getId(),
                consultation.getPatientId(),
                consultation.getDoctorId(),
                eventType.name(),
                event.getPayload(),
                actor == null ? null : actor.userId());

        // key 取问诊 id：Kafka 只保证分区内有序，同一张问诊的通知必须落在同一个分区，
        // 否则「先收到审核通过、再收到处方已开具」这种乱序会让用户的收件箱倒着长。
        eventPublisher.publishAfterCommit(
                KafkaTopics.CONSULTATION_NOTIFY, String.valueOf(consultation.getId()), payload);
    }

    /**
     * 对账：把投影（consultation.status / last_seq）与事件重算的结果比一遍。
     *
     * 这是「事件是真相源」这个说法唯一的**可验证形态**。没有它，
     * 事件表就只是一份审计日志 —— 好看，但没人能证明它和状态是一致的。
     *
     * 事件流本身非法（缺号、起点错、迁移不合法）也算不一致，并且把原因带出来；
     * 那种情况比状态对不上更严重，因为它意味着事件表已经不可信了。
     */
    @Transactional(readOnly = true)
    public ProjectionCheck verifyProjection(Long consultationId) {
        Consultation consultation = consultationRepository.findById(consultationId).orElse(null);
        if (consultation == null) {
            return new ProjectionCheck(consultationId, false, null, null, 0, 0, "问诊不存在");
        }

        List<ConsultationEvent> events = eventRepository.findByConsultationIdOrderBySeqAsc(consultationId);

        ConsultationEventReplay.ReplayedState replayed;
        try {
            replayed = ConsultationEventReplay.replay(events);
        } catch (IllegalStateException ex) {
            return new ProjectionCheck(consultationId, false,
                    consultation.getStatus(), null, consultation.getLastSeq(), 0, ex.getMessage());
        }

        boolean statusMatches = replayed.status() == consultation.getStatus();
        boolean seqMatches = replayed.lastSeq() == consultation.getLastSeq();

        if (statusMatches && seqMatches) {
            return new ProjectionCheck(consultationId, true,
                    consultation.getStatus(), replayed.status(),
                    consultation.getLastSeq(), replayed.lastSeq(), null);
        }

        String reason = String.format("投影与事件重算不一致：状态 %s vs %s，last_seq %d vs %d（事件 %d 条）",
                consultation.getStatus(), replayed.status(),
                consultation.getLastSeq(), replayed.lastSeq(), events.size());
        log.error("问诊投影不一致 consultationId={} {}", consultationId, reason);
        return new ProjectionCheck(consultationId, false,
                consultation.getStatus(), replayed.status(),
                consultation.getLastSeq(), replayed.lastSeq(), reason);
    }
}
