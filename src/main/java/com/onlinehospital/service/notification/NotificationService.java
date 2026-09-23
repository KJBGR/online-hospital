package com.onlinehospital.service.notification;

import com.onlinehospital.domain.entity.Notification;
import com.onlinehospital.messaging.NotificationPolicy;
import com.onlinehospital.repository.NotificationRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;

/**
 * 站内通知的写入与读取。
 *
 * 写入侧只服务于一个调用方（Kafka 消费者），但**没有把 INSERT 留在消费者里**：
 * 「唯一键冲突 = 已经通知过了 = 成功」这条判断是通知的幂等语义，
 * 它与表结构绑在一起，放在消费者里等于把表的知识漏到了一个消息处理类中。
 */
@Service
public class NotificationService {

    private static final Logger log = LoggerFactory.getLogger(NotificationService.class);

    private final NotificationRepository notificationRepository;
    private final TransactionTemplate transactionTemplate;

    public NotificationService(NotificationRepository notificationRepository,
                               PlatformTransactionManager transactionManager) {
        this.notificationRepository = notificationRepository;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    /**
     * 落一条通知。
     *
     * @return true = 新写入；false = 已经有一条同源的通知了（重复消费），**不是失败**
     *
     * 用显式的 TransactionTemplate，理由与 {@code ConsumeDedup.markConsumed} 完全一样：
     * 唯一键冲突会把**它所在的那个事务**标记为 rollback-only，若事务是注解开的，
     * 方法正常返回后 Spring 提交时会抛 UnexpectedRollbackException ——
     * 一次正常的重复消费被伪装成服务器错误。把 catch 摆在事务边界外面，
     * 「这是独立事务、冲突不影响外部」就是代码结构上的事实。
     *
     * 唯一键是第三层去重，也是唯一有权威的那一层：Redis 与 consumed_message 都可能失效，
     * 数据库约束不会。所以这一层的冲突必须被接住并当成成功，而不是抛出去。
     */
    public boolean create(NotificationPolicy.Recipe recipe) {
        try {
            transactionTemplate.executeWithoutResult(status -> {
                Notification notification = new Notification();
                notification.setRecipientId(recipe.recipientId());
                notification.setRecipientRole(recipe.recipientRole());
                notification.setCategory(recipe.category());
                notification.setEventType(recipe.eventType());
                notification.setSourceType(NotificationPolicy.SOURCE_CONSULTATION_EVENT);
                notification.setSourceId(recipe.sourceId());
                notification.setTargetType(recipe.targetType());
                notification.setTargetId(recipe.targetId());
                notification.setTitle(recipe.title());
                notification.setContent(recipe.content());
                notificationRepository.saveAndFlush(notification);
            });
            return true;
        } catch (DataIntegrityViolationException ex) {
            log.debug("通知已存在（第三层唯一键命中）recipientId={} source=({},{})",
                    recipe.recipientId(), NotificationPolicy.SOURCE_CONSULTATION_EVENT, recipe.sourceId());
            return false;
        }
    }

    @Transactional(readOnly = true)
    public Page<Notification> list(Long recipientId, boolean unreadOnly, Pageable pageable) {
        return unreadOnly
                ? notificationRepository.findByRecipientIdAndReadAtIsNullOrderByCreatedAtDesc(recipientId, pageable)
                : notificationRepository.findByRecipientIdOrderByCreatedAtDesc(recipientId, pageable);
    }

    @Transactional(readOnly = true)
    public long unreadCount(Long recipientId) {
        return notificationRepository.countByRecipientIdAndReadAtIsNull(recipientId);
    }

    /**
     * 标记已读。返回 false 表示「没有这条」或「已经读过了」——
     * 两种都不该报错：重复点一次已读按钮不该失败，别人的通知也不该因为
     * 「返回 404 还是 403」而泄露存在性。仓储层的条件里就带了 recipientId。
     */
    @Transactional
    public boolean markRead(Long notificationId, Long recipientId) {
        return notificationRepository.markRead(notificationId, recipientId, LocalDateTime.now()) > 0;
    }
}
