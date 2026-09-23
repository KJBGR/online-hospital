package com.onlinehospital.service.review;

import com.onlinehospital.common.BizException;
import com.onlinehospital.common.ErrorCode;
import com.onlinehospital.domain.entity.Prescription;
import com.onlinehospital.domain.entity.PrescriptionReview;
import com.onlinehospital.domain.enums.PrescriptionStatus;
import com.onlinehospital.domain.enums.RiskLevel;
import com.onlinehospital.repository.PrescriptionRepository;
import com.onlinehospital.repository.PrescriptionReviewRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;

/**
 * 一次审方的**事务单元**：各维度结果 + 处方处置，要么全落要么全不落。
 *
 * 单独成 Bean 的原因与号源回收那里完全相同：Spring 的事务是代理实现的，
 * 同一个类里方法调方法不经过代理，{@code @Transactional} 会被静默忽略，
 * 而 {@code @Modifying} 批量更新在没有事务时会直接抛 TransactionRequiredException。
 * 编排（并行跑各维度）与落库（一个事务）必须分在两个 Bean 里。
 */
@Service
public class PrescriptionReviewPersister {

    private static final Logger log = LoggerFactory.getLogger(PrescriptionReviewPersister.class);

    /** review_summary 列是 VARCHAR(1024)，超了会被数据库截断成报错 */
    private static final int SUMMARY_MAX_LENGTH = 1024;

    private final PrescriptionRepository prescriptionRepository;
    private final PrescriptionReviewRepository reviewRepository;

    public PrescriptionReviewPersister(PrescriptionRepository prescriptionRepository,
                                       PrescriptionReviewRepository reviewRepository) {
        this.prescriptionRepository = prescriptionRepository;
        this.reviewRepository = reviewRepository;
    }

    public record PersistResult(Long prescriptionId,
                                PrescriptionStatus from,
                                PrescriptionStatus to,
                                RiskLevel riskLevel,
                                boolean statusChanged) {
    }

    @Transactional
    public PersistResult persist(Long prescriptionId,
                                 List<ReviewDimensionResult> results,
                                 ReviewAggregator.Outcome outcome) {
        Prescription prescription = prescriptionRepository.findById(prescriptionId)
                .orElseThrow(() -> new BizException(ErrorCode.NOT_FOUND, "处方不存在: " + prescriptionId));

        PrescriptionStatus from = prescription.getStatus();
        PrescriptionStatus to = outcome.targetStatus();

        if (!from.canTransitionTo(to) && from != to) {
            throw new BizException(ErrorCode.ILLEGAL_STATE_TRANSITION,
                    String.format("处方 %d 当前为 %s，审方结论要求迁移到 %s", prescriptionId, from, to));
        }

        // ---- 顺序要求：CAS 必须排在删除/插入之前 ----
        // 它顺带在 prescription 行上拿了写锁，两个并发的审方请求会在这一句上排队，
        // 后到的那个发现 status 已经不是 PENDING_REVIEW，整笔事务回滚 ——
        // 于是不会出现「A 的结论被 B 的 DELETE 清掉、最后只剩 B 的三行」这种混合态。
        // 反过来的顺序没有这个保护：先删后插时两边都能删成功。
        int affected = prescriptionRepository.compareAndSetOutcome(
                prescriptionId, from, to, outcome.riskLevel(), truncate(outcome.summary()));
        if (affected == 0) {
            throw new BizException(ErrorCode.CONCURRENT_MODIFICATION,
                    "处方状态已被其他请求修改，审方结论未落库: " + prescriptionId);
        }

        // 重审：先清掉上一次的各维度行。唯一键 uk_review_prescription_dim 让「插两次」不可行，
        // 而维度是并行产出的，靠撞键报错来发现重审会让失败现场随调度顺序变化。
        int removed = reviewRepository.deleteByPrescriptionId(prescriptionId);

        List<PrescriptionReview> rows = new ArrayList<>(results.size());
        for (ReviewDimensionResult result : results) {
            PrescriptionReview row = new PrescriptionReview();
            row.setPrescriptionId(prescriptionId);
            row.setDimension(result.dimension());
            row.setVerdict(result.verdict());
            row.setScore(result.score());
            row.setDetail(result.detail());
            row.setLatencyMs((int) result.latencyMs());
            rows.add(row);
        }
        reviewRepository.saveAll(rows);

        log.info("审方落库 prescriptionId={} {} -> {} 风险={} 维度={} 覆盖旧记录={}",
                prescriptionId, from, to, outcome.riskLevel(), rows.size(), removed);

        return new PersistResult(prescriptionId, from, to, outcome.riskLevel(), from != to);
    }

    private static String truncate(String summary) {
        if (summary == null) {
            return null;
        }
        return summary.length() <= SUMMARY_MAX_LENGTH ? summary : summary.substring(0, SUMMARY_MAX_LENGTH - 3) + "...";
    }
}
