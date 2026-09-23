package com.onlinehospital.repository;

import com.onlinehospital.domain.entity.Notification;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.Optional;

public interface NotificationRepository extends JpaRepository<Notification, Long> {

    Page<Notification> findByRecipientIdOrderByCreatedAtDesc(Long recipientId, Pageable pageable);

    Page<Notification> findByRecipientIdAndReadAtIsNullOrderByCreatedAtDesc(Long recipientId, Pageable pageable);

    long countByRecipientIdAndReadAtIsNull(Long recipientId);

    /**
     * 按幂等来源查。消费侧靠它做一次便宜的预检查 ——
     * 唯一键才是权威，这里只是让重复消息不必走到抛异常那一步。
     *
     * 注意查的是 source_*（事件粒度）而不是 target_*：用后者会因为
     * 「同一个问诊里第二张处方的通知」被误判成重复而丢掉。
     */
    Optional<Notification> findByRecipientIdAndSourceTypeAndSourceId(
            Long recipientId, String sourceType, Long sourceId);

    /**
     * 标记已读。带 recipientId 条件而不是只按 id：否则就是一条越权通道 ——
     * 拿别人的通知 id 调一下就能把别人的未读清掉。
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            UPDATE Notification n
               SET n.readAt = :now
             WHERE n.id = :id
               AND n.recipientId = :recipientId
               AND n.readAt IS NULL
            """)
    int markRead(@Param("id") Long id,
                 @Param("recipientId") Long recipientId,
                 @Param("now") LocalDateTime now);
}
