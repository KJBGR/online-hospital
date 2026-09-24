package com.onlinehospital.domain.entity;

import com.onlinehospital.domain.enums.NotificationCategory;
import com.onlinehospital.domain.enums.UserRole;
import jakarta.persistence.*;
import org.hibernate.annotations.Generated;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.generator.EventType;
import org.hibernate.type.SqlTypes;
import lombok.Getter;
import lombok.Setter;

import java.time.LocalDateTime;

@Entity
@Table(name = "notification")
@Getter
@Setter
public class Notification {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "recipient_id", nullable = false)
    private Long recipientId;

    /**
     * 收件人当时的角色。冗余存一份是因为它是历史事实 ——
     * 收件人后来调岗、改角色都不该让「这条是发给医生的」变成假话。
     * 判可见性一律用 recipient_id，这个字段只用于展示与排查。
     */
    @Enumerated(EnumType.STRING)
    @JdbcTypeCode(SqlTypes.VARCHAR)
    @Column(name = "recipient_role", nullable = false, length = 20)
    private UserRole recipientRole;

    @Enumerated(EnumType.STRING)
    @JdbcTypeCode(SqlTypes.VARCHAR)
    @Column(name = "category", nullable = false, length = 32)
    private NotificationCategory category;

    @Column(name = "event_type", nullable = false, length = 40)
    private String eventType;

    @Column(name = "title", nullable = false, length = 128)
    private String title;

    @Column(name = "content", nullable = false, length = 512)
    private String content;

    /**
     * 幂等来源：这条通知由哪条 {@code consultation_event} 产生。
     * 唯一键 (recipient_id, source_type, source_id) 就是消息去重的第三层。
     *
     * 用**事件**粒度而不是业务实体粒度，理由见 V4 脚本里的注释，一句话：
     * 一个问诊里两张处方先后过审是合法的，用 consultation_id 当幂等键会把第二条通知静默吞掉。
     */
    @Column(name = "source_type", nullable = false, length = 32)
    private String sourceType;

    @Column(name = "source_id", nullable = false)
    private Long sourceId;

    /** 点进去看哪条业务数据。客户端用这一对，不参与任何判定。 */
    @Column(name = "target_type", length = 32)
    private String targetType;

    @Column(name = "target_id")
    private Long targetId;

    @Column(name = "read_at")
    private LocalDateTime readAt;

    @Generated(event = EventType.INSERT)
    @Column(name = "created_at", nullable = false, insertable = false, updatable = false)
    private LocalDateTime createdAt;
}
