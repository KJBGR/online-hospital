package com.onlinehospital.domain.entity;

import com.onlinehospital.domain.enums.AppointmentStatus;
import jakarta.persistence.*;
import org.hibernate.annotations.Generated;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.generator.EventType;
import org.hibernate.type.SqlTypes;
import lombok.Getter;
import lombok.Setter;

import java.time.LocalDateTime;

@Entity
@Table(name = "appointment")
@Getter
@Setter
public class Appointment {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "schedule_id", nullable = false)
    private Long scheduleId;

    @Column(name = "patient_id", nullable = false)
    private Long patientId;

    @Column(name = "doctor_id", nullable = false)
    private Long doctorId;

    /** 排班内的序号，由 Redis INCR 分配；同一排班内唯一 */
    @Column(name = "seq_no", nullable = false)
    private Integer seqNo;

    @Enumerated(EnumType.STRING)
    @JdbcTypeCode(SqlTypes.VARCHAR)
    @Column(name = "status", nullable = false, length = 24)
    private AppointmentStatus status;

    @Column(name = "idempotency_key", nullable = false, length = 64)
    private String idempotencyKey;

    @Column(name = "expires_at")
    private LocalDateTime expiresAt;

    /**
     * {@code @Generated} 是承重的，不是装饰：这两列由数据库的
     * {@code DEFAULT CURRENT_TIMESTAMP(3)} 填，{@code insertable=false} 让 Hibernate
     * 不在 INSERT 里写它们 —— 但**不回读**，于是刚插入的实体里这两个字段仍是 null。
     * 表现是「创建类接口的响应里 createdAt 恒为 null，而紧接着 GET 同一个资源又有值」
     * （2026-09-24 走真服务 HTTP 才发现）。加上 {@code @Generated} 后 Hibernate
     * 插入/更新后会把库里的值取回来，DB 仍是唯一的时间来源。
     */
    @Generated(event = EventType.INSERT)
    @Column(name = "created_at", nullable = false, insertable = false, updatable = false)
    private LocalDateTime createdAt;

    @Generated(event = {EventType.INSERT, EventType.UPDATE})
    @Column(name = "updated_at", nullable = false, insertable = false, updatable = false)
    private LocalDateTime updatedAt;
}
