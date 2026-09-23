package com.onlinehospital.service.review;

import com.onlinehospital.common.BizException;
import com.onlinehospital.common.ErrorCode;
import com.onlinehospital.domain.entity.Prescription;
import com.onlinehospital.domain.entity.PrescriptionReview;
import com.onlinehospital.domain.enums.PrescriptionStatus;
import com.onlinehospital.domain.enums.ReviewDimension;
import com.onlinehospital.domain.enums.ReviewVerdict;
import com.onlinehospital.domain.enums.RiskLevel;
import com.onlinehospital.repository.PrescriptionRepository;
import com.onlinehospital.repository.PrescriptionReviewRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 审方落库的事务单元。
 *
 * 顺序要求是这一层的全部要点：CAS 必须排在删除/插入之前。
 * 它顺带在最外层拿了 prescription 行的写锁，把并发的两次审方串起来；
 * 反过来先删后插时，两边都能删成功，最后留下的是两次审方混合出来的三个维度。
 */
@ExtendWith(MockitoExtension.class)
class PrescriptionReviewPersisterTest {

    private static final Long PID = 55L;

    @Mock
    private PrescriptionRepository prescriptionRepository;
    @Mock
    private PrescriptionReviewRepository reviewRepository;

    private PrescriptionReviewPersister persister;

    @BeforeEach
    void setUp() {
        persister = new PrescriptionReviewPersister(prescriptionRepository, reviewRepository);
    }

    @Test
    @DisplayName("CAS 排在删除旧记录之前，删除排在插入之前")
    void casRunsFirstThenReplace() {
        givenPrescription(PrescriptionStatus.PENDING_REVIEW);
        when(prescriptionRepository.compareAndSetOutcome(any(), any(), any(), any(), any())).thenReturn(1);

        persister.persist(PID, results(), approve());

        InOrder inOrder = inOrder(prescriptionRepository, reviewRepository);
        inOrder.verify(prescriptionRepository)
                .compareAndSetOutcome(eq(PID), eq(PrescriptionStatus.PENDING_REVIEW),
                        eq(PrescriptionStatus.APPROVED), eq(RiskLevel.NONE), anyString());
        inOrder.verify(reviewRepository).deleteByPrescriptionId(PID);
        inOrder.verify(reviewRepository).saveAll(anyList());
    }

    @Test
    @DisplayName("CAS 没赢：整笔不落，不删旧记录也不插新记录")
    void losingTheCasRollsBackEverything() {
        givenPrescription(PrescriptionStatus.PENDING_REVIEW);
        when(prescriptionRepository.compareAndSetOutcome(any(), any(), any(), any(), any())).thenReturn(0);

        assertThatThrownBy(() -> persister.persist(PID, results(), approve()))
                .isInstanceOf(BizException.class)
                .extracting(ex -> ((BizException) ex).errorCode())
                .isEqualTo(ErrorCode.CONCURRENT_MODIFICATION);

        verify(reviewRepository, never()).deleteByPrescriptionId(any());
        verify(reviewRepository, never()).saveAll(anyList());
    }

    @Test
    @DisplayName("状态机不允许的迁移：在碰任何表之前就拒掉")
    void illegalTransitionIsRejectedBeforeTouchingAnything() {
        givenPrescription(PrescriptionStatus.DRAFT);

        // DRAFT 只能去 PENDING_REVIEW / REJECTED
        assertThatThrownBy(() -> persister.persist(PID, results(), approve()))
                .isInstanceOf(BizException.class)
                .extracting(ex -> ((BizException) ex).errorCode())
                .isEqualTo(ErrorCode.ILLEGAL_STATE_TRANSITION);

        verify(prescriptionRepository, never()).compareAndSetOutcome(any(), any(), any(), any(), any());
        verify(reviewRepository, never()).deleteByPrescriptionId(any());
    }

    @Test
    @DisplayName("审方失败时处方留在待审：expected == next 合法，风险与摘要照写")
    void sameStatusIsAllowedAndStillWritesTheRisk() {
        givenPrescription(PrescriptionStatus.PENDING_REVIEW);
        when(prescriptionRepository.compareAndSetOutcome(any(), any(), any(), any(), any())).thenReturn(1);

        PrescriptionReviewPersister.PersistResult result = persister.persist(PID, results(),
                new ReviewAggregator.Outcome(PrescriptionStatus.PENDING_REVIEW, RiskLevel.HIGH, "维度跑失败"));

        assertThat(result.statusChanged()).isFalse();
        assertThat(result.from()).isEqualTo(PrescriptionStatus.PENDING_REVIEW);
        assertThat(result.to()).isEqualTo(PrescriptionStatus.PENDING_REVIEW);
        assertThat(result.riskLevel()).isEqualTo(RiskLevel.HIGH);

        // 状态不变也要写：否则读侧看到一张待审处方却没有风险等级
        verify(prescriptionRepository).compareAndSetOutcome(
                PID, PrescriptionStatus.PENDING_REVIEW, PrescriptionStatus.PENDING_REVIEW,
                RiskLevel.HIGH, "维度跑失败");
    }

    @Test
    @DisplayName("三个维度各自成行，结论/分数/明细/耗时都带过去")
    void everyDimensionBecomesOneRow() {
        givenPrescription(PrescriptionStatus.PENDING_REVIEW);
        when(prescriptionRepository.compareAndSetOutcome(any(), any(), any(), any(), any())).thenReturn(1);

        persister.persist(PID, results(), approve());

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<PrescriptionReview>> captor = ArgumentCaptor.forClass(List.class);
        verify(reviewRepository).saveAll(captor.capture());

        List<PrescriptionReview> rows = captor.getValue();
        assertThat(rows).hasSize(3);
        assertThat(rows).allSatisfy(row -> assertThat(row.getPrescriptionId()).isEqualTo(PID));
        assertThat(rows).extracting(PrescriptionReview::getDimension)
                .containsExactlyInAnyOrder(ReviewDimension.INTERACTION, ReviewDimension.DOSAGE,
                        ReviewDimension.INDICATION);
        assertThat(rows).allSatisfy(row -> assertThat(row.getLatencyMs()).isNotNull());
    }

    @Test
    @DisplayName("结论摘要超长时截断 —— review_summary 是 VARCHAR(1024)，超了整笔事务会失败")
    void oversizedSummaryIsTruncated() {
        givenPrescription(PrescriptionStatus.PENDING_REVIEW);
        when(prescriptionRepository.compareAndSetOutcome(any(), any(), any(), any(), any())).thenReturn(1);

        String huge = "审".repeat(2000);
        persister.persist(PID, results(),
                new ReviewAggregator.Outcome(PrescriptionStatus.APPROVED, RiskLevel.NONE, huge));

        ArgumentCaptor<String> captor = ArgumentCaptor.forClass(String.class);
        verify(prescriptionRepository).compareAndSetOutcome(any(), any(), any(), any(), captor.capture());
        assertThat(captor.getValue()).hasSize(1024).endsWith("...");
    }

    @Test
    @DisplayName("处方不存在：NOT_FOUND")
    void missingPrescription() {
        when(prescriptionRepository.findById(PID)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> persister.persist(PID, results(), approve()))
                .isInstanceOf(BizException.class)
                .extracting(ex -> ((BizException) ex).errorCode())
                .isEqualTo(ErrorCode.NOT_FOUND);
    }

    private void givenPrescription(PrescriptionStatus status) {
        Prescription prescription = new Prescription();
        prescription.setId(PID);
        prescription.setStatus(status);
        when(prescriptionRepository.findById(PID)).thenReturn(Optional.of(prescription));
    }

    private static ReviewAggregator.Outcome approve() {
        return new ReviewAggregator.Outcome(PrescriptionStatus.APPROVED, RiskLevel.NONE, "三维审核：通过=3");
    }

    private static List<ReviewDimensionResult> results() {
        return List.of(
                new ReviewDimensionResult(ReviewDimension.INTERACTION, ReviewVerdict.PASS, 0, List.of(Map.of("a", 1)), 5),
                new ReviewDimensionResult(ReviewDimension.DOSAGE, ReviewVerdict.PASS, 0, List.of(Map.of("b", 2)), 6),
                new ReviewDimensionResult(ReviewDimension.INDICATION, ReviewVerdict.PASS, 0, List.of(), 7));
    }
}
