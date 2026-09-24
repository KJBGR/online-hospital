package com.onlinehospital.domain.entity;

import jakarta.persistence.*;
import org.hibernate.annotations.Generated;
import org.hibernate.generator.EventType;
import lombok.Getter;
import lombok.Setter;

import java.math.BigDecimal;
import java.time.LocalDateTime;

@Entity
@Table(name = "prescription_item")
@Getter
@Setter
public class PrescriptionItem {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "prescription_id", nullable = false)
    private Long prescriptionId;

    @Column(name = "drug_id", nullable = false)
    private Long drugId;

    @Column(name = "dosage", nullable = false, precision = 10, scale = 3)
    private BigDecimal dosage;

    @Column(name = "dosage_unit", nullable = false, length = 16)
    private String dosageUnit;

    @Column(name = "frequency", nullable = false, length = 16)
    private String frequency;

    /** 每日给药次数。剂量维度审核要把 dosage × times_per_day 与日上限比。 */
    @Column(name = "times_per_day", nullable = false)
    private Integer timesPerDay;

    @Column(name = "duration_days", nullable = false)
    private Integer durationDays;

    @Column(name = "route", nullable = false, length = 24)
    private String route;

    @Column(name = "quantity", nullable = false)
    private Integer quantity;

    @Generated(event = EventType.INSERT)
    @Column(name = "created_at", nullable = false, insertable = false, updatable = false)
    private LocalDateTime createdAt;
}
