package com.onlinehospital.controller;

import com.onlinehospital.common.Result;
import com.onlinehospital.domain.entity.Consultation;
import com.onlinehospital.domain.entity.ConsultationEvent;
import com.onlinehospital.domain.entity.ConsultationMessage;
import com.onlinehospital.domain.enums.MessageContentType;
import com.onlinehospital.domain.enums.UserRole;
import com.onlinehospital.security.CurrentUserHolder;
import com.onlinehospital.security.RateLimit;
import com.onlinehospital.security.RequireRole;
import com.onlinehospital.service.consultation.ConsultationMessageService;
import com.onlinehospital.service.consultation.ConsultationService;
import com.onlinehospital.service.consultation.ConsultationTransitionService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/**
 * 问诊闭环：发起 → 接诊 → 对话 → （开方/取消）→ 结束。
 *
 * <b>除发起与接诊外，其余端点一律只要求「已登录」</b>，准入判定交给
 * {@link ConsultationService#requireVisible}。这不是偷懒：谁能看一条问诊取决于是不是它的参与者，
 * 而那要读到问诊行才知道，控制器手里只有一个 id。在控制器里再写一遍等价判断，
 * 就是让同一条规则有两个实现 —— 迟早分叉，且分叉时没有任何编译期信号。
 *
 * 例外是 {@code verify}：它是运维对账工具，与患者和医生都无关，所以接口层直接收到 ADMIN。
 * 服务层的可见性检查仍在（兜底），两层都收得住。
 */
@RestController
@RequestMapping("/api/consultations")
public class ConsultationController {

    private final ConsultationService consultationService;
    private final ConsultationMessageService messageService;

    public ConsultationController(ConsultationService consultationService,
                                  ConsultationMessageService messageService) {
        this.consultationService = consultationService;
        this.messageService = messageService;
    }

    public record CreateRequest(@NotNull Long appointmentId,
                                @NotBlank @Size(max = 2000) String chiefComplaint) {
    }

    public record CancelRequest(String reason) {
    }

    public record SendMessageRequest(@NotBlank @Size(max = 4000) String content,
                                     MessageContentType contentType,
                                     String clientMsgId) {
    }

    public record ConsultationView(Long id,
                                   Long appointmentId,
                                   Long patientId,
                                   Long doctorId,
                                   Long departmentId,
                                   String status,
                                   String chiefComplaint,
                                   Long lastSeq,
                                   LocalDateTime startedAt,
                                   LocalDateTime finishedAt,
                                   LocalDateTime createdAt) {

        static ConsultationView of(Consultation c) {
            return new ConsultationView(c.getId(),
                    c.getAppointmentId(),
                    c.getPatientId(),
                    c.getDoctorId(),
                    c.getDepartmentId(),
                    c.getStatus().name(),
                    c.getChiefComplaint(),
                    c.getLastSeq(),
                    c.getStartedAt(),
                    c.getFinishedAt(),
                    c.getCreatedAt());
        }
    }

    public record EventView(Long id,
                            Long seq,
                            String eventType,
                            Map<String, Object> payload,
                            Long actorId,
                            String actorRole,
                            LocalDateTime occurredAt) {

        static EventView of(ConsultationEvent e) {
            return new EventView(e.getId(),
                    e.getSeq(),
                    e.getEventType().name(),
                    e.getPayload(),
                    e.getActorId(),
                    e.getActorRole() == null ? null : e.getActorRole().name(),
                    e.getOccurredAt());
        }
    }

    public record MessageView(Long id,
                              Long senderId,
                              String senderRole,
                              String contentType,
                              String content,
                              LocalDateTime createdAt) {

        static MessageView of(ConsultationMessage m) {
            return new MessageView(m.getId(),
                    m.getSenderId(),
                    m.getSenderRole().name(),
                    m.getContentType().name(),
                    m.getContent(),
                    m.getCreatedAt());
        }
    }

    /** 状态迁移的返回值。控制器只回显，不做解释。 */
    public record TransitionView(Long consultationId,
                                 String from,
                                 String to,
                                 String eventType,
                                 long seq,
                                 boolean changedStatus) {

        static TransitionView of(ConsultationTransitionService.TransitionResult r) {
            return new TransitionView(r.consultationId(),
                    r.from().name(),
                    r.to().name(),
                    r.eventType().name(),
                    r.seq(),
                    r.changedStatus());
        }
    }

    /** 投影与事件重算的对账结果。 */
    public record VerifyView(Long consultationId,
                             boolean consistent,
                             String projected,
                             String replayed,
                             long projectedSeq,
                             long replayedSeq,
                             String reason) {

        static VerifyView of(ConsultationTransitionService.ProjectionCheck c) {
            return new VerifyView(c.consultationId(),
                    c.consistent(),
                    c.projected() == null ? null : c.projected().name(),
                    c.replayed() == null ? null : c.replayed().name(),
                    c.projectedSeq(),
                    c.replayedSeq(),
                    c.reason());
        }
    }

    @PostMapping
    @RequireRole(UserRole.PATIENT)
    public Result<ConsultationView> create(@Valid @RequestBody CreateRequest request) {
        Consultation consultation = consultationService.create(
                request.appointmentId(), CurrentUserHolder.requireUserId(), request.chiefComplaint());
        return Result.ok(ConsultationView.of(consultation));
    }

    @GetMapping("/mine")
    @RequireRole(UserRole.PATIENT)
    public Result<List<ConsultationView>> mine() {
        return Result.ok(consultationService.mine(CurrentUserHolder.requireUserId()).stream()
                .map(ConsultationView::of)
                .toList());
    }

    @GetMapping("/doctor-queue")
    @RequireRole(UserRole.DOCTOR)
    public Result<List<ConsultationView>> doctorQueue() {
        return Result.ok(consultationService.waitingFor(CurrentUserHolder.requireUserId()).stream()
                .map(ConsultationView::of)
                .toList());
    }

    @GetMapping("/{id}")
    @RequireRole
    public Result<ConsultationView> detail(@PathVariable Long id) {
        return Result.ok(ConsultationView.of(
                consultationService.requireVisible(id, CurrentUserHolder.require())));
    }

    @PostMapping("/{id}/join")
    @RequireRole(UserRole.DOCTOR)
    public Result<TransitionView> join(@PathVariable Long id) {
        return Result.ok(TransitionView.of(
                consultationService.join(id, CurrentUserHolder.require())));
    }

    @PostMapping("/{id}/cancel")
    @RequireRole
    public Result<TransitionView> cancel(@PathVariable Long id,
                                         @RequestBody(required = false) CancelRequest request) {
        String reason = request == null ? null : request.reason();
        return Result.ok(TransitionView.of(
                consultationService.cancel(id, CurrentUserHolder.require(), reason)));
    }

    /** 事件时间线。append-only 的账本，顺序由 seq 保证。 */
    @GetMapping("/{id}/events")
    @RequireRole
    public Result<List<EventView>> events(@PathVariable Long id) {
        return Result.ok(consultationService.timeline(id, CurrentUserHolder.require()).stream()
                .map(EventView::of)
                .toList());
    }

    /**
     * 对账：把 consultation 上的投影与「从事件流重算一遍」的结果比一比。
     *
     * 只给管理员：它不产生任何业务动作，是排查「投影和账本对不上」用的。
     * 开放给患者/医生只会让他们看到一堆自己无法处理的不一致告警。
     */
    @GetMapping("/{id}/verify")
    @RequireRole(UserRole.ADMIN)
    public Result<VerifyView> verify(@PathVariable Long id) {
        return Result.ok(VerifyView.of(
                consultationService.verify(id, CurrentUserHolder.require())));
    }

    /**
     * 发消息。限流额度给得比别的接口宽（突发 20 条、之后每秒 10 条）：
     * 对话是唯一一个人会连着打十几个请求的入口，额度定小了会直接把正常问诊卡住，
     * 而这条链本来就有 clientMsgId 去重挡重复提交 —— 限流在这里防的是刷屏，不是重复。
     */
    @PostMapping("/{id}/messages")
    @RequireRole({UserRole.PATIENT, UserRole.DOCTOR})
    @RateLimit(usage = "consult:msg", capacity = 20, refillPerSecond = 10)
    public Result<MessageView> send(@PathVariable Long id,
                                    @Valid @RequestBody SendMessageRequest request) {
        ConsultationMessage message = messageService.send(id,
                CurrentUserHolder.require(),
                request.content(),
                request.contentType(),
                request.clientMsgId());
        return Result.ok(MessageView.of(message));
    }

    /**
     * 拉取对话。带 {@code afterId} 就是增量轮询 —— 用 id 而不是时间戳做游标，
     * 同毫秒内的多条消息按时间戳分页会漏。
     */
    @GetMapping("/{id}/messages")
    @RequireRole
    public Result<List<MessageView>> messages(@PathVariable Long id,
                                              @RequestParam(required = false) Long afterId) {
        return Result.ok(messageService.listAfter(id, afterId, CurrentUserHolder.require()).stream()
                .map(MessageView::of)
                .toList());
    }
}
