package com.onlinehospital.service.consultation;

import com.onlinehospital.common.BizException;
import com.onlinehospital.common.ErrorCode;
import com.onlinehospital.domain.entity.ConsultationMessage;
import com.onlinehospital.domain.enums.ConsultationEventType;
import com.onlinehospital.domain.enums.MessageContentType;
import com.onlinehospital.domain.enums.UserRole;
import com.onlinehospital.security.CurrentUser;
import com.onlinehospital.repository.ConsultationMessageRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 问诊对话的追加与拉取。
 *
 * <b>为什么每条消息都要走一次状态迁移服务</b>（{@link ConsultationTransitionService#apply}）：
 * 那是系统里唯一判定「这个状态还收不收消息」的地方。绕开它直接写表的话，
 * 已结束的问诊还能继续被灌消息，而库里看不出任何异常 —— 消息表有行、问诊状态是 FINISHED，
 * 两者都是「合法数据」。代价是每条消息会对 consultation 那一行做一次 CAS UPDATE，
 * 同一问诊的高频对话会在这行上排队。这是刻意的取舍：先要状态的正确性，
 * 吞吐靠「一个问诊的参与者只有两个人」这个事实兜着。
 *
 * 事件的 payload 只放 {@code messageId} 与发送方角色，**不放正文** ——
 * 正文在 consultation_message 里，事件表是状态机的账本，不是聊天记录的副本。
 * 放进去会让事件表随对话量线性膨胀，而回放状态压根不需要正文。
 */
@Service
public class ConsultationMessageService {

    private static final Logger log = LoggerFactory.getLogger(ConsultationMessageService.class);

    private final ConsultationMessageRepository messageRepository;
    private final ConsultationTransitionService transitionService;
    private final ConsultationService consultationService;

    public ConsultationMessageService(ConsultationMessageRepository messageRepository,
                                      ConsultationTransitionService transitionService,
                                      ConsultationService consultationService) {
        this.messageRepository = messageRepository;
        this.transitionService = transitionService;
        this.consultationService = consultationService;
    }

    /**
     * 发送一条消息。
     *
     * 去重有三层，这里用两层，第三层在 DB：
     *   1. {@code clientMsgId} 查一次 —— 重试的正常路径走这里，省一次异常
     *   2. 唯一索引 {@code uk_msg_client} —— 并发下两个请求双双通过第 1 层，靠它挡
     *   3. 客户端不传 clientMsgId 时两层都不成立，此时**没有**去重能力（见下面的注释）
     *
     * @param clientMsgId 客户端生成的幂等 id，可为 null（那就放弃去重）
     */
    @Transactional
    public ConsultationMessage send(Long consultationId,
                                    CurrentUser actor,
                                    String content,
                                    MessageContentType contentType,
                                    String clientMsgId) {
        // 可见性即发言权：患者本人 / 接诊医生。管理员能看但不能替患者发言，
        // 所以这里单独判而不是复用 requireVisible 的 ADMIN 分支。
        consultationService.requireVisible(consultationId, actor);
        requireSpeaker(actor);

        if (content == null || content.isBlank()) {
            throw new BizException(ErrorCode.BAD_REQUEST, "消息内容不能为空");
        }

        if (clientMsgId != null && !clientMsgId.isBlank()) {
            Optional<ConsultationMessage> existing =
                    messageRepository.findByConsultationIdAndClientMsgId(consultationId, clientMsgId);
            if (existing.isPresent()) {
                log.debug("消息幂等命中 consultationId={} clientMsgId={}", consultationId, clientMsgId);
                return existing.get();
            }
        }

        ConsultationMessage message = new ConsultationMessage();
        message.setConsultationId(consultationId);
        message.setSenderId(actor.userId());
        message.setSenderRole(actor.role());
        message.setContentType(contentType == null ? MessageContentType.TEXT : contentType);
        message.setContent(content);
        message.setClientMsgId(clientMsgId == null || clientMsgId.isBlank() ? null : clientMsgId);

        ConsultationMessage saved;
        try {
            saved = messageRepository.saveAndFlush(message);
        } catch (DataIntegrityViolationException ex) {
            // 与并发的那一条撞了唯一键。异常已把事务标记为回滚，**必须抛**，
            // 在这里 return 对手写进去的那条会在提交时变成 UnexpectedRollbackException。
            throw new BizException(ErrorCode.CONFLICT, "消息重复提交，请刷新后查看");
        }

        // 顺序：先落消息再追加事件。反过来的话事件里的 messageId 还没生成，
        // 而 payload 里塞一个「稍后才知道」的占位值比不塞更糟 —— 读的人会以为它是真的。
        // 状态非法时这里会抛，整笔事务（含上面那条消息）一起回滚。
        transitionService.apply(consultationId, ConsultationEventType.MESSAGE_SENT,
                Map.of("messageId", saved.getId(), "senderRole", actor.role().name()), actor);

        return saved;
    }

    /** 全量拉取。 */
    public List<ConsultationMessage> list(Long consultationId, CurrentUser actor) {
        consultationService.requireVisible(consultationId, actor);
        return messageRepository.findByConsultationIdOrderByIdAsc(consultationId);
    }

    /**
     * 增量拉取：只取 {@code afterId} 之后的。
     *
     * 用 id 而不是时间戳做游标：同一毫秒内可以落多条消息，按时间戳分页会漏
     * （时间戳相等的那几条要么全取要么全不取），而 id 严格单调。
     */
    public List<ConsultationMessage> listAfter(Long consultationId, Long afterId, CurrentUser actor) {
        consultationService.requireVisible(consultationId, actor);
        if (afterId == null || afterId <= 0) {
            return messageRepository.findByConsultationIdOrderByIdAsc(consultationId);
        }
        return messageRepository.findByConsultationIdAndIdGreaterThanOrderByIdAsc(consultationId, afterId);
    }

    /**
     * 谁能在问诊里发言。
     *
     * 药师不在其中：他的入口是处方审核，不需要、也不应该在问诊对话里留痕。
     * 放开的话，一条药师发言会被记成「问诊消息」，而那与本次审方结论是两回事。
     */
    private void requireSpeaker(CurrentUser actor) {
        if (actor == null) {
            throw new BizException(ErrorCode.UNAUTHORIZED);
        }
        if (actor.role() != UserRole.PATIENT && actor.role() != UserRole.DOCTOR) {
            throw new BizException(ErrorCode.FORBIDDEN, "只有问诊双方可以发送消息");
        }
    }
}
