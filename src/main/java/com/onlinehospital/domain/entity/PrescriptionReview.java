package com.onlinehospital.domain.entity;

import com.onlinehospital.domain.enums.ReviewDimension;
import com.onlinehospital.domain.enums.ReviewVerdict;
import jakarta.persistence.*;
import lombok.Getter;
import lombok.Setter;
import org.hibernate.annotations.Generated;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.generator.EventType;
import org.hibernate.type.SqlTypes;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

@Entity
@Table(name = "prescription_review")
@Getter
@Setter
public class PrescriptionReview {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "prescription_id", nullable = false)
    private Long prescriptionId;

    @Enumerated(EnumType.STRING)
    @JdbcTypeCode(SqlTypes.VARCHAR)
    @Column(name = "dimension", nullable = false, length = 20)
    private ReviewDimension dimension;

    @Enumerated(EnumType.STRING)
    @JdbcTypeCode(SqlTypes.VARCHAR)
    @Column(name = "verdict", nullable = false, length = 16)
    private ReviewVerdict verdict;

    @Column(name = "score", nullable = false)
    private Integer score = 0;

    /** 逐条命中的明细，供药师点开看 */
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "detail", nullable = false)
    private List<Map<String, Object>> detail;

    @Column(name = "latency_ms")
    private Integer latencyMs;

    @Generated(event = EventType.INSERT)
    @Column(name = "created_at", nullable = false, insertable = false, updatable = false)
    private LocalDateTime createdAt;
}
