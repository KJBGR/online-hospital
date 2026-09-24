package com.onlinehospital.domain.entity;

import jakarta.persistence.*;
import org.hibernate.annotations.Generated;
import org.hibernate.generator.EventType;
import lombok.Getter;
import lombok.Setter;

import java.time.LocalDateTime;

/**
 * Kafka 消费去重的落库层。
 *
 * 唯一索引 (topic, consumer_group, message_id) 是第二层去重 ——
 * 第一层在 Redis（SETNX，挡住瞬时重复投递），第三层是业务表的唯一键
 * （挡住跳过前两层的情况）。三层不是冗余：Redis 会丢、业务键不覆盖所有场景。
 */
@Entity
@Table(name = "consumed_message")
@Getter
@Setter
public class ConsumedMessage {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "message_id", nullable = false, length = 64)
    private String messageId;

    @Column(name = "topic", nullable = false, length = 128)
    private String topic;

    @Column(name = "consumer_group", nullable = false, length = 128)
    private String consumerGroup;

    @Generated(event = EventType.INSERT)
    @Column(name = "consumed_at", nullable = false, insertable = false, updatable = false)
    private LocalDateTime consumedAt;
}
