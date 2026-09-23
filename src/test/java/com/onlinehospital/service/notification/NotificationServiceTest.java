package com.onlinehospital.service.notification;

import com.onlinehospital.domain.entity.Notification;
import com.onlinehospital.domain.enums.NotificationCategory;
import com.onlinehospital.domain.enums.UserRole;
import com.onlinehospital.messaging.NotificationPolicy;
import com.onlinehospital.repository.NotificationRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 通知的写入侧。
 *
 * 唯一值得单独测的行为是：**唯一键冲突要接住并返回 false**，而不是抛出去。
 * 那是去重的第三层，也是唯一有权威的一层 —— 它的冲突是「重复消费」的正常结局，
 * 不是错误。抛出去的话，每条重复消息都会走满重试进死信。
 *
 * 另外钉住「source_* 用于幂等、target_* 只用于跳转」这个分工真的落到了实体上：
 * 两者写反了不会报错，只会让第二条通知被唯一键吞掉。
 */
class NotificationServiceTest {

    private NotificationRepository notificationRepository;
    private NotificationService notificationService;

    @BeforeEach
    void setUp() {
        notificationRepository = mock(NotificationRepository.class);
        PlatformTransactionManager txManager = mock(PlatformTransactionManager.class);
        when(txManager.getTransaction(any(TransactionDefinition.class))).thenReturn(mock(TransactionStatus.class));
        notificationService = new NotificationService(notificationRepository, txManager);
    }

    @Test
    @DisplayName("落库时 source 取事件 id、target 取业务 id，两者不能写反")
    void sourceAndTargetAreDifferentThings() {
        assertThat(notificationService.create(recipe())).isTrue();

        Notification saved = capture();
        assertThat(saved.getSourceType()).isEqualTo(NotificationPolicy.SOURCE_CONSULTATION_EVENT);
        assertThat(saved.getSourceId()).as("幂等键 = 事件 id").isEqualTo(700L);
        assertThat(saved.getTargetType()).isEqualTo(NotificationPolicy.TARGET_PRESCRIPTION);
        assertThat(saved.getTargetId()).as("跳转目标 = 处方 id").isEqualTo(88L);
        assertThat(saved.getRecipientId()).isEqualTo(1001L);
        assertThat(saved.getRecipientRole()).isEqualTo(UserRole.PATIENT);
        assertThat(saved.getCategory()).isEqualTo(NotificationCategory.PRESCRIPTION);
    }

    @Test
    @DisplayName("唯一键冲突 → 返回 false，不抛：重复消费是正常结局，不是错误")
    void duplicateReturnsFalseInsteadOfThrowing() {
        when(notificationRepository.saveAndFlush(any()))
                .thenThrow(new DataIntegrityViolationException("uk_notification_source"));

        assertThat(notificationService.create(recipe())).isFalse();
    }

    @Test
    @DisplayName("未读数交给仓储层统计 —— 服务层不自己数，也不加第二层判断")
    void unreadCountDelegates() {
        when(notificationRepository.countByRecipientIdAndReadAtIsNull(1001L)).thenReturn(3L);

        assertThat(notificationService.unreadCount(1001L)).isEqualTo(3L);
    }

    @Test
    @DisplayName("只看未读与看全部走不同的查询方法")
    void unreadOnlySelectsTheOtherQuery() {
        Pageable pageable = PageRequest.of(0, 20);

        notificationService.list(1001L, true, pageable);
        verify(notificationRepository).findByRecipientIdAndReadAtIsNullOrderByCreatedAtDesc(1001L, pageable);

        notificationService.list(1001L, false, pageable);
        verify(notificationRepository).findByRecipientIdOrderByCreatedAtDesc(1001L, pageable);
    }

    @Test
    @DisplayName("标记已读带 recipientId 条件：只按 id 就是一条越权通道")
    void markReadIsScopedToTheRecipient() {
        when(notificationRepository.markRead(eq(5L), eq(1001L), any(LocalDateTime.class))).thenReturn(1);

        assertThat(notificationService.markRead(5L, 1001L)).isTrue();

        verify(notificationRepository).markRead(eq(5L), eq(1001L), any(LocalDateTime.class));
    }

    @Test
    @DisplayName("没有可标记的行（别人的 / 已读的 / 不存在的）→ 返回 false，不报错")
    void markReadIsIdempotent() {
        when(notificationRepository.markRead(any(), any(), any())).thenReturn(0);

        assertThat(notificationService.markRead(5L, 1001L)).isFalse();
    }

    private NotificationPolicy.Recipe recipe() {
        return new NotificationPolicy.Recipe(1001L, UserRole.PATIENT, NotificationCategory.PRESCRIPTION,
                "REVIEW_DONE", 700L, NotificationPolicy.TARGET_PRESCRIPTION, 88L,
                "处方审核通过", "处方已通过药师审核，可以取药了");
    }

    private Notification capture() {
        ArgumentCaptor<Notification> captor = ArgumentCaptor.forClass(Notification.class);
        verify(notificationRepository).saveAndFlush(captor.capture());
        return captor.getValue();
    }
}
