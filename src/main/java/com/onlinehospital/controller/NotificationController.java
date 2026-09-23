package com.onlinehospital.controller;

import com.onlinehospital.common.PageView;
import com.onlinehospital.common.Result;
import com.onlinehospital.domain.entity.Notification;
import com.onlinehospital.security.CurrentUserHolder;
import com.onlinehospital.security.RequireRole;
import com.onlinehospital.service.notification.NotificationService;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDateTime;

/**
 * 站内通知。**收件人永远是当前登录用户，没有「按 id 查别人的通知」这种入口。**
 *
 * 全部只要求「已登录」，用一个裸的 {@code @RequireRole}：任何一个角色都有自己的收件箱，
 * 写死角色列表只会在新增角色时漏掉一个。
 *
 * 反过来说，这里**不提供任何带 recipientId 参数的接口** —— 那等于把「查谁的通知」
 * 变成一个可以自由填的参数，而权限判定就得在方法体里再写一遍。
 * 收件人从登录态里取，越权在结构上不可能。
 */
@RestController
@RequestMapping("/api/notifications")
public class NotificationController {

    /** 与 {@code DrugController} 的取值一致：一页最多 100，防止 size=100000 把库拖垮。 */
    private static final int MAX_PAGE_SIZE = 100;

    private final NotificationService notificationService;

    public NotificationController(NotificationService notificationService) {
        this.notificationService = notificationService;
    }

    public record NotificationView(Long id,
                                   String category,
                                   String eventType,
                                   String title,
                                   String content,
                                   String targetType,
                                   Long targetId,
                                   boolean read,
                                   LocalDateTime createdAt) {

        static NotificationView of(Notification n) {
            return new NotificationView(n.getId(),
                    n.getCategory().name(),
                    n.getEventType(),
                    n.getTitle(),
                    n.getContent(),
                    n.getTargetType(),
                    n.getTargetId(),
                    n.getReadAt() != null,
                    n.getCreatedAt());
        }
    }

    /** 未读数的信封。包一层对象而不是直接返回数字：裸数字将来加不了字段。 */
    public record UnreadCountView(long count) {
    }

    /**
     * 我的通知。{@code unreadOnly} 默认 false —— 收件箱默认展示全部，
     * 「只看未读」是一次显式筛选，把它设成默认会让用户以为历史通知被删了。
     */
    @GetMapping
    @RequireRole
    public Result<PageView<NotificationView>> mine(
            @RequestParam(defaultValue = "false") boolean unreadOnly,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {

        Long me = CurrentUserHolder.requireUserId();
        Page<Notification> result = notificationService.list(
                me, unreadOnly, PageRequest.of(Math.max(page, 0), clampSize(size)));
        return Result.ok(PageView.of(result, result.getContent().stream().map(NotificationView::of).toList()));
    }

    /**
     * 未读数。单独一个接口而不是让客户端翻完所有页去数：
     * 红点要的是「有几条」，而列表页一次只取一页，客户端自己数必然数错。
     */
    @GetMapping("/unread-count")
    @RequireRole
    public Result<UnreadCountView> unreadCount() {
        Long me = CurrentUserHolder.requireUserId();
        return Result.ok(new UnreadCountView(notificationService.unreadCount(me)));
    }

    /**
     * 标记已读。**幂等**：重复点、点别人的、点不存在的，一律返回成功。
     *
     * 为什么不区分：(1) 重复点一次已读不是错误；
     * (2) 「别人的通知」返回 404 还是 403 的差别本身就是一条 id 枚举通道 ——
     * 403 等于确认「这个 id 存在」。本仓库在别处也是这个口径。
     */
    @PostMapping("/{id}/read")
    @RequireRole
    public Result<Void> markRead(@PathVariable Long id) {
        notificationService.markRead(id, CurrentUserHolder.requireUserId());
        return Result.ok();
    }

    private int clampSize(int size) {
        if (size <= 0) {
            return 20;
        }
        return Math.min(size, MAX_PAGE_SIZE);
    }
}
