package com.onlinehospital.controller;

import com.onlinehospital.common.PageView;
import com.onlinehospital.common.Result;
import com.onlinehospital.domain.entity.DeadLetter;
import com.onlinehospital.domain.enums.DeadLetterStatus;
import com.onlinehospital.security.RequireRole;
import com.onlinehospital.domain.enums.UserRole;
import com.onlinehospital.service.deadletter.DeadLetterService;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDateTime;
import java.util.Map;

/**
 * 死信的运维入口。
 *
 * <b>只给 ADMIN。</b> 与 {@code ConsultationController.verify} 同一个判断：
 * 这里的每个动作都不产生面向患者/医生的业务，而是「排查并处置一条失败的消息」。
 * 开放给别的角色，他们除了看到一堆自己无法处理的失败记录之外什么也做不了；
 * 而「重投」更是能直接改变业务状态的动作，不能靠「反正他们不会点」来防。
 *
 * <b>它要把 {@code payload} 原样返回。</b> 这是本接口唯一值得解释的地方：
 * 排障的人需要看到的就是那条消息本身（哪个处方、什么参数），
 * 只给一个「处理失败」的计数，等于要求他去别处把消息拼回来。
 */
@RestController
@RequestMapping("/api/dead-letters")
public class DeadLetterController {

    /** 与其它控制器一致：一页最多 100。 */
    private static final int MAX_PAGE_SIZE = 100;

    private final DeadLetterService deadLetterService;

    public DeadLetterController(DeadLetterService deadLetterService) {
        this.deadLetterService = deadLetterService;
    }

    public record DeadLetterView(Long id,
                                 String topic,
                                 String consumerGroup,
                                 String messageKey,
                                 String messageId,
                                 Map<String, Object> payload,
                                 String errorClass,
                                 String errorMessage,
                                 int attempts,
                                 String status,
                                 LocalDateTime replayedAt,
                                 LocalDateTime createdAt) {

        static DeadLetterView of(DeadLetter d) {
            return new DeadLetterView(d.getId(),
                    d.getTopic(),
                    d.getConsumerGroup(),
                    d.getMessageKey(),
                    d.getMessageId(),
                    d.getPayload(),
                    d.getErrorClass(),
                    d.getErrorMessage(),
                    d.getAttempts(),
                    d.getStatus().name(),
                    d.getReplayedAt(),
                    d.getCreatedAt());
        }
    }

    /** 三个状态各有多少条。包一层对象而不是返回 Map：Map 的 key 是枚举，序列化出去的形状不稳定。 */
    public record CountsView(long pending, long replayed, long discarded) {

        static CountsView of(Map<DeadLetterStatus, Long> counts) {
            return new CountsView(
                    counts.getOrDefault(DeadLetterStatus.PENDING, 0L),
                    counts.getOrDefault(DeadLetterStatus.REPLAYED, 0L),
                    counts.getOrDefault(DeadLetterStatus.DISCARDED, 0L));
        }
    }

    /** 处置结果。{@code changed=false} = 这行本来就不是 PENDING，什么也没做（不是错误）。 */
    public record DispositionView(boolean changed) {
    }

    /** 不传 status 看全部。传了非法值由 GlobalExceptionHandler 判成 400，不会变成 500。 */
    @GetMapping
    @RequireRole(UserRole.ADMIN)
    public Result<PageView<DeadLetterView>> list(
            @RequestParam(required = false) DeadLetterStatus status,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {

        Page<DeadLetter> result = deadLetterService.list(
                status, PageRequest.of(Math.max(page, 0), clampSize(size)));
        return Result.ok(PageView.of(result, result.getContent().stream().map(DeadLetterView::of).toList()));
    }

    @GetMapping("/counts")
    @RequireRole(UserRole.ADMIN)
    public Result<CountsView> counts() {
        return Result.ok(CountsView.of(deadLetterService.counts()));
    }

    /** 按原 messageId 重投回原 topic。返回 {@code changed=false} 表示这行已经处置过了。 */
    @PostMapping("/{id}/replay")
    @RequireRole(UserRole.ADMIN)
    public Result<DispositionView> replay(@PathVariable Long id) {
        return Result.ok(new DispositionView(deadLetterService.replay(id)));
    }

    @PostMapping("/{id}/discard")
    @RequireRole(UserRole.ADMIN)
    public Result<DispositionView> discard(@PathVariable Long id) {
        return Result.ok(new DispositionView(deadLetterService.discard(id)));
    }

    private int clampSize(int size) {
        if (size <= 0) {
            return 20;
        }
        return Math.min(size, MAX_PAGE_SIZE);
    }
}
