package com.onlinehospital.repository;

import com.onlinehospital.domain.entity.ConsumedMessage;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.Optional;

public interface ConsumedMessageRepository extends JpaRepository<ConsumedMessage, Long> {

    Optional<ConsumedMessage> findByTopicAndConsumerGroupAndMessageId(String topic, String consumerGroup, String messageId);

    /**
     * 直接 INSERT，靠唯一索引判重。
     *
     * 不用「先 select 再 insert」：那在并发消费下是典型的 check-then-act，
     * 两个消费者会同时查到「没处理过」。让唯一索引去冲突，捕获异常才是对的。
     *
     * 名字里没有 ignore：这里**不是** INSERT IGNORE。MySQL 的 INSERT IGNORE 会把
     * 字段截断、外键失败之类的真实错误一起吞掉，只留下一行 warning。冲突时抛
     * {@code DataIntegrityViolationException} 更精确 —— 调用方至少能确定「这是一次约束冲突」。
     */
    @Modifying
    @Query(value = """
            INSERT INTO consumed_message (message_id, topic, consumer_group)
            VALUES (:messageId, :topic, :consumerGroup)
            """, nativeQuery = true)
    void insertConsumed(@Param("messageId") String messageId,
                        @Param("topic") String topic,
                        @Param("consumerGroup") String consumerGroup);

    /** 清理过期记录，避免去重表无限增长 */
    @Modifying
    @Query("DELETE FROM ConsumedMessage c WHERE c.consumedAt < :before")
    int deleteOlderThan(@Param("before") LocalDateTime before);
}
