package com.onlinehospital.domain.entity;

import com.onlinehospital.domain.enums.DoctorTitle;
import jakarta.persistence.*;
import org.hibernate.annotations.Generated;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.generator.EventType;
import org.hibernate.type.SqlTypes;
import lombok.Getter;
import lombok.Setter;

import java.time.LocalDateTime;

@Entity
@Table(name = "doctor_profile")
@Getter
@Setter
public class DoctorProfile {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** 关联 sys_user.id，用裸列不用 @OneToOne —— 避免懒加载和序列化的连带问题 */
    @Column(name = "user_id", nullable = false)
    private Long userId;

    @Column(name = "department_id", nullable = false)
    private Long departmentId;

    @Enumerated(EnumType.STRING)
    @JdbcTypeCode(SqlTypes.VARCHAR)
    @Column(name = "title", nullable = false, length = 32)
    private DoctorTitle title;

    @Column(name = "specialty")
    private String specialty;

    @Column(name = "license_no", nullable = false, length = 64)
    private String licenseNo;

    @Column(name = "prescription_quota", nullable = false)
    private Integer prescriptionQuota = 5;

    @Generated(event = EventType.INSERT)
    @Column(name = "created_at", nullable = false, insertable = false, updatable = false)
    private LocalDateTime createdAt;
}
