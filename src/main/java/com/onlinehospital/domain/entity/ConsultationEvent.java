package com.onlinehospital.domain.entity;

import com.onlinehospital.domain.enums.ConsultationEventType;
import com.onlinehospital.domain.enums.UserRole;
import jakarta.persistence.*;
import lombok.Getter;
import lombok.Setter;
import org.hibernate.annotations.Generated;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.generator.EventType;
import org.hibernate.type.SqlTypes;

import java.time.LocalDateTime;
import java.util.Map;

/**
 * append-only。这个实体**故意不提供 setter 之外的更新路径** ——
 * 没有 status 之类的可变字段，落库即终态，改只能靠追加新事件。
 */
@Entity
@Table(name = "consultation_event")
@Getter
@Setter
public class ConsultationEvent {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "consultation_id", nullable = false)
    private Long consultationId;

    /** 单个问诊内单调递增，从 1 开始。唯一索引保证不重号。 */
    @Column(name = "seq", nullable = false)
    private Long seq;

    @Enumerated(EnumType.STRING)
    @JdbcTypeCode(SqlTypes.VARCHAR)
    @Column(name = "event_type", nullable = false, length = 40)
    private ConsultationEventType eventType;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "payload", nullable = false)
    private Map<String, Object> payload;

    @Column(name = "actor_id")
    private Long actorId;

    @Enumerated(EnumType.STRING)
    @JdbcTypeCode(SqlTypes.VARCHAR)
    @Column(name = "actor_role", length = 20)
    private UserRole actorRole;

    /** 业务时间，与 created_at（写入时间）区分：补录历史事件时两者会不同 */
    @Column(name = "occurred_at", nullable = false)
    private LocalDateTime occurredAt;

    @Generated(event = EventType.INSERT)
    @Column(name = "created_at", nullable = false, insertable = false, updatable = false)
    private LocalDateTime createdAt;
}
