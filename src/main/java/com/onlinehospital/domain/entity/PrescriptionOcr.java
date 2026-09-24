package com.onlinehospital.domain.entity;

import com.onlinehospital.domain.enums.OcrStatus;
import jakarta.persistence.*;
import lombok.Getter;
import lombok.Setter;
import org.hibernate.annotations.Generated;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.generator.EventType;
import org.hibernate.type.SqlTypes;

import java.time.LocalDateTime;
import java.util.Map;

@Entity
@Table(name = "prescription_ocr")
@Getter
@Setter
public class PrescriptionOcr {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "consultation_id")
    private Long consultationId;

    @Column(name = "patient_id", nullable = false)
    private Long patientId;

    /** 图片的存储位置，二进制不入库 */
    @Column(name = "image_ref", nullable = false, length = 512)
    private String imageRef;

    /**
     * 内容哈希。同一张图重复上传直接命中，不去调模型。
     * 定长 CHAR —— 长度恒定且只做等值比较，不需要 VARCHAR 的长度前缀。
     */
    @Column(name = "image_sha256", nullable = false, columnDefinition = "char(64)")
    private String imageSha256;

    @Enumerated(EnumType.STRING)
    @JdbcTypeCode(SqlTypes.VARCHAR)
    @Column(name = "status", nullable = false, length = 16)
    private OcrStatus status;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "extracted")
    private Map<String, Object> extracted;

    @Column(name = "raw_text", columnDefinition = "TEXT")
    private String rawText;

    @Column(name = "model", length = 64)
    private String model;

    @Column(name = "latency_ms")
    private Integer latencyMs;

    @Column(name = "error_msg", length = 512)
    private String errorMsg;

    @Generated(event = EventType.INSERT)
    @Column(name = "created_at", nullable = false, insertable = false, updatable = false)
    private LocalDateTime createdAt;
}
