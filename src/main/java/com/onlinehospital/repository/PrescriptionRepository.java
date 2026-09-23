package com.onlinehospital.repository;

import com.onlinehospital.domain.entity.Prescription;
import com.onlinehospital.domain.enums.PrescriptionStatus;
import com.onlinehospital.domain.enums.RiskLevel;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

public interface PrescriptionRepository extends JpaRepository<Prescription, Long> {

    List<Prescription> findByConsultationIdOrderByIdAsc(Long consultationId);

    Optional<Prescription> findByPrescriptionNo(String prescriptionNo);

    List<Prescription> findByStatusOrderByCreatedAtAsc(PrescriptionStatus status);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            UPDATE Prescription p
               SET p.status = :next
             WHERE p.id = :id
               AND p.status = :expected
            """)
    int compareAndSetStatus(@Param("id") Long id,
                            @Param("expected") PrescriptionStatus expected,
                            @Param("next") PrescriptionStatus next);

    /**
     * 审方落定：状态、风险等级、结论摘要必须在**同一条 UPDATE** 里推进。
     *
     * 分开写会出现「状态已 APPROVED 而 risk_level 还是 NULL」的中间态 ——
     * 读侧看到一张已通过的处方却不知道它的风险等级，而这正是药师列表页要用的字段。
     *
     * {@code expected == next} 是合法输入（审方失败时处方留在 PENDING_REVIEW 不动），
     * 此时状态不变但仍要写入风险等级与摘要，WHERE 条件照旧起并发保护作用。
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            UPDATE Prescription p
               SET p.status = :next,
                   p.riskLevel = :riskLevel,
                   p.reviewSummary = :summary
             WHERE p.id = :id
               AND p.status = :expected
            """)
    int compareAndSetOutcome(@Param("id") Long id,
                             @Param("expected") PrescriptionStatus expected,
                             @Param("next") PrescriptionStatus next,
                             @Param("riskLevel") RiskLevel riskLevel,
                             @Param("summary") String summary);
}
