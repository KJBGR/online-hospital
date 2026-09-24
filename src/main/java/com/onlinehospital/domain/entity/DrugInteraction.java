package com.onlinehospital.domain.entity;

import com.onlinehospital.domain.enums.InteractionSeverity;
import jakarta.persistence.*;
import org.hibernate.annotations.Generated;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.generator.EventType;
import org.hibernate.type.SqlTypes;
import lombok.Getter;
import lombok.Setter;

import java.time.LocalDateTime;

/**
 * 相互作用有向图的边。
 *
 * 有向：from_drug_id 影响 to_drug_id。严重度挂在边上而不是药品上 ——
 * 「阿司匹林 + 华法林」这个组合的风险，不属于阿司匹林也不属于华法林单独任何一个。
 */
@Entity
@Table(name = "drug_interaction")
@Getter
@Setter
public class DrugInteraction {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "from_drug_id", nullable = false)
    private Long fromDrugId;

    @Column(name = "to_drug_id", nullable = false)
    private Long toDrugId;

    @Enumerated(EnumType.STRING)
    @JdbcTypeCode(SqlTypes.VARCHAR)
    @Column(name = "severity", nullable = false, length = 20)
    private InteractionSeverity severity;

    @Column(name = "mechanism", length = 64)
    private String mechanism;

    @Column(name = "description", nullable = false, length = 512)
    private String description;

    @Column(name = "requires_action", nullable = false)
    private Boolean requiresAction = Boolean.FALSE;

    @Generated(event = EventType.INSERT)
    @Column(name = "created_at", nullable = false, insertable = false, updatable = false)
    private LocalDateTime createdAt;
}
