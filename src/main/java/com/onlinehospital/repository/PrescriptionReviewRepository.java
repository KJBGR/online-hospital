package com.onlinehospital.repository;

import com.onlinehospital.domain.entity.PrescriptionReview;
import com.onlinehospital.domain.enums.ReviewVerdict;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;

public interface PrescriptionReviewRepository extends JpaRepository<PrescriptionReview, Long> {

    List<PrescriptionReview> findByPrescriptionIdOrderByDimensionAsc(Long prescriptionId);

    /**
     * 重审前清掉上一次的各维度行。
     *
     * 不靠 {@code uk_review_prescription_dim} 撞唯一键再改插入：维度是并行写的，
     * 撞键时哪一行先失败不确定，返回给调用方的错误会随调度顺序变化，排查时现场每次都不一样。
     * 先删后插，同一事务内，结果确定。
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("DELETE FROM PrescriptionReview r WHERE r.prescriptionId = :prescriptionId")
    int deleteByPrescriptionId(@Param("prescriptionId") Long prescriptionId);

    /** 有没有维度是执行失败的 —— 判「维度齐了没」时必须查这个，不能只数行数 */
    List<PrescriptionReview> findByPrescriptionIdAndVerdict(Long prescriptionId, ReviewVerdict verdict);

    List<PrescriptionReview> findByPrescriptionIdIn(Collection<Long> prescriptionIds);
}
