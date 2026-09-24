package com.onlinehospital.domain.entity;

import com.onlinehospital.domain.enums.DeadLetterStatus;
import jakarta.persistence.*;
import org.hibernate.annotations.Generated;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.generator.EventType;
import org.hibernate.type.SqlTypes;
import lombok.Getter;
import lombok.Setter;

import java.time.LocalDateTime;
import java.util.Map;

/**
 * 重试耗尽的消息。由 {@code DeadLetterConsumer} 写入，只增不删（状态可变）。
 *
 * payload 存原始消息体而不是「处理失败」这个事实：排障时要看的就是原始消息，
 * 只留一个计数的话，这张表唯一的作用就变成了证明「我们丢过消息」。
 */
@Entity
@Table(name = "dead_letter")
@Getter
@Setter
public class DeadLetter {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "topic", nullable = false, length = 128)
    private String topic;

    @Column(name = "consumer_group", nullable = false, length = 128)
    private String consumerGroup;

    @Column(name = "message_key", length = 128)
    private String messageKey;

    @Column(name = "message_id", length = 64)
    private String messageId;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "payload")
    private Map<String, Object> payload;

    @Column(name = "error_class", nullable = false, length = 255)
    private String errorClass;

    @Column(name = "error_message", length = 1024)
    private String errorMessage;

    /** 投递尝试次数，含首次。1 表示一次都没重试过就直接死了。 */
    @Column(name = "attempts", nullable = false)
    private Integer attempts;

    @Enumerated(EnumType.STRING)
    @JdbcTypeCode(SqlTypes.VARCHAR)
    @Column(name = "status", nullable = false, length = 16)
    private DeadLetterStatus status = DeadLetterStatus.PENDING;

    @Column(name = "replayed_at")
    private LocalDateTime replayedAt;

    @Generated(event = EventType.INSERT)
    @Column(name = "created_at", nullable = false, insertable = false, updatable = false)
    private LocalDateTime createdAt;
}
