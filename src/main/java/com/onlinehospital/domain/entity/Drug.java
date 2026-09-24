package com.onlinehospital.domain.entity;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.Setter;
import org.hibernate.annotations.Generated;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.generator.EventType;
import org.hibernate.type.SqlTypes;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

@Entity
@Table(name = "drug")
@Getter
@Setter
public class Drug {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "code", nullable = false, length = 32)
    private String code;

    @Column(name = "name", nullable = false, length = 128)
    private String name;

    @Column(name = "generic_name", nullable = false, length = 128)
    private String genericName;

    @Column(name = "category", nullable = false, length = 64)
    private String category;

    @Column(name = "spec", nullable = false, length = 64)
    private String spec;

    @Column(name = "max_daily_dose", precision = 10, scale = 3)
    private BigDecimal maxDailyDose;

    @Column(name = "dose_unit", length = 16)
    private String doseUnit;

    /**
     * 禁忌症关键词表。存 JSON 数组是因为它在审方时是「整组一起读」的，
     * 不需要按单个关键词反查 —— 开一张子表只会多一次 join。
     */
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "contraindications", nullable = false)
    private List<Map<String, Object>> contraindications;

    @Column(name = "rx_only", nullable = false)
    private Boolean rxOnly = Boolean.TRUE;

    @Generated(event = EventType.INSERT)
    @Column(name = "created_at", nullable = false, insertable = false, updatable = false)
    private LocalDateTime createdAt;
}
