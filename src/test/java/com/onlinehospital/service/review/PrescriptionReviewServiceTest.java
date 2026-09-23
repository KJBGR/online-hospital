package com.onlinehospital.service.review;

import com.onlinehospital.common.BizException;
import com.onlinehospital.common.ErrorCode;
import com.onlinehospital.domain.entity.Drug;
import com.onlinehospital.domain.entity.Prescription;
import com.onlinehospital.domain.entity.PrescriptionItem;
import com.onlinehospital.domain.enums.PrescriptionStatus;
import com.onlinehospital.domain.enums.ReviewDimension;
import com.onlinehospital.domain.enums.ReviewVerdict;
import com.onlinehospital.domain.enums.RiskLevel;
import com.onlinehospital.repository.ConsultationRepository;
import com.onlinehospital.repository.DrugRepository;
import com.onlinehospital.repository.PrescriptionItemRepository;
import com.onlinehospital.repository.PrescriptionRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 审方的两段编排：本地维度并行 + 语义维度单跑。
 *
 * 这一层要回答的是两个问题：**维度跑挂了会怎样**，以及**两段预算有没有互相串**。
 * 并行让第一个问题变尖锐 —— 异常被包进 ExecutionException、超时被 cancel、
 * 线程池被关闭时 invokeAll 直接抛 —— 三条路径上任何一条被写成
 * 「catch 住、跳过、返回剩下的维度」，处方就会以「审过了」的姿态放行。
 *
 * 第二个问题同样致命且更隐蔽：语义维度走模型要几秒，如果它和本地维度共用那 1.5 秒的预算，
 * 它**每一次**都会被取消，于是恒定 ERROR —— 一个永远不生效却看起来「已接入」的维度。
 */
@ExtendWith(MockitoExtension.class)
class PrescriptionReviewServiceTest {

    private static final Long PID = 77L;

    @Mock
    private PrescriptionRepository prescriptionRepository;
    @Mock
    private PrescriptionItemRepository itemRepository;
    @Mock
    private DrugRepository drugRepository;
    @Mock
    private ConsultationRepository consultationRepository;
    @Mock
    private PrescriptionReviewPersister persister;

    private ExecutorService executor;

    @BeforeEach
    void setUp() {
        executor = Executors.newFixedThreadPool(3);
        lenient().when(prescriptionRepository.findById(PID)).thenReturn(Optional.of(pendingPrescription()));
        lenient().when(itemRepository.findByPrescriptionIdOrderByIdAsc(PID)).thenReturn(List.of(item(1L)));
        lenient().when(drugRepository.findByIdIn(anyCollection())).thenReturn(List.of(drug(1L)));
    }

    @AfterEach
    void tearDown() {
        executor.shutdownNow();
    }

    @Test
    @DisplayName("全维度通过 → 处方推进到 APPROVED，结果条数与维度数一致")
    void allDimensionsPass() {
        PrescriptionReviewService service = service(1500, passingAll());
        givenPersistSucceeds(PrescriptionStatus.APPROVED, RiskLevel.NONE);

        PrescriptionReviewService.ReviewOutcome outcome = service.review(PID);

        assertThat(outcome.status()).isEqualTo(PrescriptionStatus.APPROVED);
        assertThat(outcome.riskLevel()).isEqualTo(RiskLevel.NONE);
        // 条数必须等于枚举里的维度数：少一条就是某个维度从结果里消失了
        assertThat(outcome.dimensions()).hasSize(ReviewDimension.values().length);
        assertThat(dimension(outcome, ReviewDimension.SEMANTIC).verdict()).isEqualTo(ReviewVerdict.PASS);
        assertThat(outcome.statusChanged()).isTrue();

        verify(persister).persist(eq(PID), anyList(),
                argThat(o -> o.targetStatus() == PrescriptionStatus.APPROVED));
    }

    @Test
    @DisplayName("本地维度没给出定论时，语义维度照常跑，结论原样进结果")
    void semanticRunsWhenTheLocalPhaseLeftSomethingToDecide() {
        AtomicBoolean called = new AtomicBoolean(false);
        DimensionReviewer semantic = FakeAgent.of(ReviewDimension.SEMANTIC, context -> {
            called.set(true);
            return new ReviewDimensionResult(ReviewDimension.SEMANTIC, ReviewVerdict.WARN, 40,
                    List.of(Map.of("reason", "疗程偏长")), 5);
        });
        PrescriptionReviewService service = service(1500,
                List.of(FakeAgent.passing(ReviewDimension.INTERACTION), FakeAgent.passing(ReviewDimension.DOSAGE),
                        FakeAgent.passing(ReviewDimension.INDICATION), semantic));
        givenPersistSucceeds(PrescriptionStatus.APPROVED, RiskLevel.MEDIUM);

        PrescriptionReviewService.ReviewOutcome outcome = service.review(PID);

        assertThat(called).isTrue();
        assertThat(dimension(outcome, ReviewDimension.SEMANTIC).verdict()).isEqualTo(ReviewVerdict.WARN);
    }

    @Test
    @DisplayName("本地维度已经 BLOCK → 跳过语义维度，一次模型调用都不花")
    void semanticIsSkippedWhenALocalDimensionBlocks() {
        AtomicBoolean called = new AtomicBoolean(false);
        DimensionReviewer semantic = FakeAgent.of(ReviewDimension.SEMANTIC, context -> {
            called.set(true);
            return FakeAgent.pass(ReviewDimension.SEMANTIC);
        });
        PrescriptionReviewService service = service(1500,
                List.of(FakeAgent.blocking(ReviewDimension.INTERACTION), FakeAgent.passing(ReviewDimension.DOSAGE),
                        FakeAgent.passing(ReviewDimension.INDICATION), semantic));
        givenPersistSucceeds(PrescriptionStatus.REJECTED, RiskLevel.BLOCK);

        PrescriptionReviewService.ReviewOutcome outcome = service.review(PID);

        assertThat(called).as("结论已经定了，再花一次模型调用毫无意义").isFalse();
        ReviewDimensionResult skipped = dimension(outcome, ReviewDimension.SEMANTIC);
        assertThat(skipped.verdict())
                .as("按设计没跑，不是跑挂了 —— 记 ERROR 会把这个正常行为变成一次转人工")
                .isEqualTo(ReviewVerdict.SKIPPED);
        assertThat(String.valueOf(skipped.detail().get(0).get("skipped"))).contains("INTERACTION=BLOCK");
    }

    @Test
    @DisplayName("本地维度有 ERROR → 同样跳过语义维度（ERROR 的处置本来就优先于 BLOCK）")
    void semanticIsSkippedWhenALocalDimensionErrors() {
        DimensionReviewer boom = FakeAgent.of(ReviewDimension.DOSAGE, context -> {
            throw new IllegalStateException("数据库连接断了");
        });
        PrescriptionReviewService service = service(1500,
                List.of(FakeAgent.passing(ReviewDimension.INTERACTION), boom, FakeAgent.passing(ReviewDimension.INDICATION),
                        FakeAgent.passing(ReviewDimension.SEMANTIC)));
        givenPersistSucceeds(PrescriptionStatus.PENDING_REVIEW, RiskLevel.HIGH);

        PrescriptionReviewService.ReviewOutcome outcome = service.review(PID);

        assertThat(dimension(outcome, ReviewDimension.SEMANTIC).verdict()).isEqualTo(ReviewVerdict.SKIPPED);
        assertThat(outcome.status()).isEqualTo(PrescriptionStatus.PENDING_REVIEW);
    }

    @Test
    @DisplayName("语义维度有自己的预算：本地 1500ms 过了它还能跑，200ms 到点才取消它")
    void theSemanticPhaseHasItsOwnBudget() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        DimensionReviewer hangingSemantic = FakeAgent.of(ReviewDimension.SEMANTIC, context -> {
            FakeAgent.hang(release);
            return FakeAgent.pass(ReviewDimension.SEMANTIC);
        });

        try {
            // 本地预算给足 1500ms，语义预算只有 200ms。
            // 若两者共用一个预算，本地维度也会一起被算成超时 —— 那正是这条用例要排除的。
            PrescriptionReviewService service = service(1500, 200, 100,
                    List.of(FakeAgent.passing(ReviewDimension.INTERACTION), FakeAgent.passing(ReviewDimension.DOSAGE),
                            FakeAgent.passing(ReviewDimension.INDICATION), hangingSemantic));
            givenPersistSucceeds(PrescriptionStatus.PENDING_REVIEW, RiskLevel.HIGH);

            PrescriptionReviewService.ReviewOutcome outcome = service.review(PID);

            assertThat(dimension(outcome, ReviewDimension.INTERACTION).verdict()).isEqualTo(ReviewVerdict.PASS);
            ReviewDimensionResult semantic = dimension(outcome, ReviewDimension.SEMANTIC);
            assertThat(semantic.verdict()).isEqualTo(ReviewVerdict.ERROR);
            assertThat(String.valueOf(semantic.detail().get(0).get("error")))
                    .as("报的必须是语义那份额度，报成 1500 会让人去查错地方")
                    .contains("200ms");
            assertThat(outcome.status()).isEqualTo(PrescriptionStatus.PENDING_REVIEW);
        } finally {
            release.countDown();
        }
    }

    @Test
    @DisplayName("语义预算小于单次模型调用超时 → 构造就失败（否则语义维度会恒定超时，看起来像「模型太慢」）")
    void semanticBudgetMustFitAtLeastOneCall() {
        assertThatThrownBy(() -> new PrescriptionReviewService(passingAll(), executor, prescriptionRepository,
                itemRepository, drugRepository, consultationRepository, persister, 1500, 500, 8000))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("semantic-timeout-ms")
                .hasMessageContaining("llm.timeout-ms");
    }

    @Test
    @DisplayName("维度抛异常 → 该维度 ERROR，结论留在待审而不是通过")
    void aThrowingDimensionNeverBecomesAPass() {
        DimensionReviewer boom = FakeAgent.of(ReviewDimension.DOSAGE, context -> {
            throw new IllegalStateException("数据库连接断了");
        });
        PrescriptionReviewService service = service(1500,
                List.of(FakeAgent.passing(ReviewDimension.INTERACTION), boom, FakeAgent.passing(ReviewDimension.INDICATION),
                        FakeAgent.passing(ReviewDimension.SEMANTIC)));
        givenPersistSucceeds(PrescriptionStatus.PENDING_REVIEW, RiskLevel.HIGH);

        PrescriptionReviewService.ReviewOutcome outcome = service.review(PID);

        ReviewDimensionResult failed = dimension(outcome, ReviewDimension.DOSAGE);
        assertThat(failed.verdict()).isEqualTo(ReviewVerdict.ERROR);
        assertThat(String.valueOf(failed.detail().get(0).get("error"))).contains("数据库连接断了");

        // 关键：不能是 APPROVED
        assertThat(outcome.status()).isEqualTo(PrescriptionStatus.PENDING_REVIEW);
    }

    @Test
    @DisplayName("维度卡住不返回 → 到点取消并记 ERROR，不无限等")
    void aHangingDimensionTimesOut() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        DimensionReviewer hanging = FakeAgent.of(ReviewDimension.INTERACTION, context -> {
            FakeAgent.hang(release);
            return FakeAgent.pass(ReviewDimension.INTERACTION);
        });

        try {
            PrescriptionReviewService service = service(200,
                    List.of(hanging, FakeAgent.passing(ReviewDimension.DOSAGE), FakeAgent.passing(ReviewDimension.INDICATION),
                            FakeAgent.passing(ReviewDimension.SEMANTIC)));
            givenPersistSucceeds(PrescriptionStatus.PENDING_REVIEW, RiskLevel.HIGH);

            PrescriptionReviewService.ReviewOutcome outcome = service.review(PID);

            assertThat(dimension(outcome, ReviewDimension.INTERACTION).verdict())
                    .isEqualTo(ReviewVerdict.ERROR);
            assertThat(outcome.status()).isEqualTo(PrescriptionStatus.PENDING_REVIEW);
            // 另外两个维度不受影响，照常出结论
            assertThat(dimension(outcome, ReviewDimension.DOSAGE).verdict()).isEqualTo(ReviewVerdict.PASS);
        } finally {
            release.countDown();
        }
    }

    @Test
    @DisplayName("超时是按**一批**的整体算的，不是每个维度各给一遍")
    void theTimeoutIsPerBatchNotPerDimension() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        List<DimensionReviewer> allSlow = new ArrayList<>();
        for (ReviewDimension d : ReviewDimension.values()) {
            if (d.required()) {
                allSlow.add(FakeAgent.of(d, context -> {
                    FakeAgent.hang(release);
                    return FakeAgent.pass(d);
                }));
            }
        }
        allSlow.add(FakeAgent.passing(ReviewDimension.SEMANTIC));

        try {
            // 三个本地维度各卡住不返回，整批上限 200ms。
            // 逐维度计时的实现会在这里等到 3×上限，而调用方以为上限是 200ms。
            PrescriptionReviewService service = service(200, allSlow);
            givenPersistSucceeds(PrescriptionStatus.PENDING_REVIEW, RiskLevel.HIGH);

            long startedAt = System.currentTimeMillis();
            PrescriptionReviewService.ReviewOutcome outcome = service.review(PID);
            long elapsed = System.currentTimeMillis() - startedAt;

            assertThat(outcome.dimensions().stream().filter(r -> r.dimension().required())
                    .allMatch(r -> r.verdict() == ReviewVerdict.ERROR)).isTrue();
            assertThat(elapsed).isLessThan(3000);
            // 本地批整批 ERROR 之后语义批被跳过 —— 少花一次模型调用，且结论不受影响
            assertThat(dimension(outcome, ReviewDimension.SEMANTIC).verdict()).isEqualTo(ReviewVerdict.SKIPPED);
        } finally {
            release.countDown();
        }
    }

    @Test
    @DisplayName("线程池已关闭 → 本地维度全 ERROR，绝不返回空结果当「没查出问题」")
    void aShutDownExecutorFailsEveryLocalDimension() {
        executor.shutdownNow();
        PrescriptionReviewService service = service(1500, passingAll());
        givenPersistSucceeds(PrescriptionStatus.PENDING_REVIEW, RiskLevel.HIGH);

        PrescriptionReviewService.ReviewOutcome outcome = service.review(PID);

        assertThat(outcome.dimensions().stream().filter(r -> r.dimension().required())
                .allMatch(r -> r.verdict() == ReviewVerdict.ERROR))
                .as("池子没了就什么都审不出来，这时候必须全是 ERROR")
                .isTrue();
        assertThat(outcome.status()).isEqualTo(PrescriptionStatus.PENDING_REVIEW);
    }

    @Test
    @DisplayName("非待审处方：早停，不跑任何维度")
    void onlyPendingPrescriptionsAreReviewed() {
        Prescription approved = pendingPrescription();
        approved.setStatus(PrescriptionStatus.APPROVED);
        when(prescriptionRepository.findById(PID)).thenReturn(Optional.of(approved));

        AtomicBoolean reviewerCalled = new AtomicBoolean(false);
        DimensionReviewer spyReviewer = FakeAgent.of(ReviewDimension.INTERACTION, context -> {
            reviewerCalled.set(true);
            return FakeAgent.pass(ReviewDimension.INTERACTION);
        });
        PrescriptionReviewService service = service(1500,
                List.of(spyReviewer, FakeAgent.passing(ReviewDimension.DOSAGE), FakeAgent.passing(ReviewDimension.INDICATION),
                        FakeAgent.passing(ReviewDimension.SEMANTIC)));

        assertThatThrownBy(() -> service.review(PID))
                .isInstanceOf(BizException.class)
                .extracting(ex -> ((BizException) ex).errorCode())
                .isEqualTo(ErrorCode.ILLEGAL_STATE_TRANSITION);

        // 早停的意义：不白跑三维（要查图、读药品），也给出一句能听懂的错误
        assertThat(reviewerCalled).isFalse();
        verify(persister, never()).persist(any(), anyList(), any());
    }

    @Test
    @DisplayName("空处方：直接拒，绝不返回三维全 PASS")
    void emptyPrescriptionIsRejected() {
        when(itemRepository.findByPrescriptionIdOrderByIdAsc(PID)).thenReturn(List.of());
        PrescriptionReviewService service = service(1500, passingAll());

        assertThatThrownBy(() -> service.review(PID))
                .isInstanceOf(BizException.class)
                .extracting(ex -> ((BizException) ex).errorCode())
                .isEqualTo(ErrorCode.BAD_REQUEST);
    }

    @Test
    @DisplayName("处方不存在：NOT_FOUND")
    void missingPrescription() {
        when(prescriptionRepository.findById(PID)).thenReturn(Optional.empty());
        PrescriptionReviewService service = service(1500, passingAll());

        assertThatThrownBy(() -> service.review(PID))
                .isInstanceOf(BizException.class)
                .extracting(ex -> ((BizException) ex).errorCode())
                .isEqualTo(ErrorCode.NOT_FOUND);
    }

    @Test
    @DisplayName("维度注册不全：构造就失败，「三维」不能静默退化成两维")
    void incompleteDimensionRegistrationFailsFast() {
        assertThatThrownBy(() -> service(1500, List.of(FakeAgent.passing(ReviewDimension.INTERACTION),
                FakeAgent.passing(ReviewDimension.DOSAGE))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("INDICATION");
    }

    @Test
    @DisplayName("维度结论原样进落库，不在编排层被改写")
    void dimensionResultsArePassedThroughUnchanged() {
        PrescriptionReviewService service = service(1500,
                List.of(FakeAgent.blocking(ReviewDimension.INTERACTION), FakeAgent.passing(ReviewDimension.DOSAGE),
                        FakeAgent.passing(ReviewDimension.INDICATION), FakeAgent.passing(ReviewDimension.SEMANTIC)));
        givenPersistSucceeds(PrescriptionStatus.REJECTED, RiskLevel.BLOCK);

        service.review(PID);

        verify(persister).persist(eq(PID), argThat(results -> results.stream()
                .anyMatch(r -> r.dimension() == ReviewDimension.INTERACTION && r.verdict() == ReviewVerdict.BLOCK)), any());
    }

    private void givenPersistSucceeds(PrescriptionStatus status, RiskLevel risk) {
        when(persister.persist(eq(PID), anyList(), any())).thenReturn(
                new PrescriptionReviewPersister.PersistResult(PID, PrescriptionStatus.PENDING_REVIEW, status, risk,
                        status != PrescriptionStatus.PENDING_REVIEW));
    }

    private PrescriptionReviewService service(long parallelTimeoutMs, List<DimensionReviewer> reviewers) {
        return service(parallelTimeoutMs, 1000, 500, reviewers);
    }

    private PrescriptionReviewService service(long parallelTimeoutMs,
                                              long semanticTimeoutMs,
                                              long llmTimeoutMs,
                                              List<DimensionReviewer> reviewers) {
        return new PrescriptionReviewService(reviewers, executor, prescriptionRepository, itemRepository,
                drugRepository, consultationRepository, persister,
                parallelTimeoutMs, semanticTimeoutMs, llmTimeoutMs);
    }

    private static ReviewDimensionResult dimension(PrescriptionReviewService.ReviewOutcome outcome,
                                                   ReviewDimension dimension) {
        return outcome.dimensions().stream()
                .filter(r -> r.dimension() == dimension)
                .findFirst()
                .orElseThrow(() -> new AssertionError("结果里缺少维度 " + dimension));
    }

    private static List<DimensionReviewer> passingAll() {
        return List.of(FakeAgent.passing(ReviewDimension.INTERACTION), FakeAgent.passing(ReviewDimension.DOSAGE),
                FakeAgent.passing(ReviewDimension.INDICATION), FakeAgent.passing(ReviewDimension.SEMANTIC));
    }

    private static Prescription pendingPrescription() {
        Prescription prescription = new Prescription();
        prescription.setId(PID);
        prescription.setConsultationId(9L);
        prescription.setStatus(PrescriptionStatus.PENDING_REVIEW);
        prescription.setPrescriptionNo("RX-TEST");
        return prescription;
    }

    private static PrescriptionItem item(Long drugId) {
        PrescriptionItem item = new PrescriptionItem();
        item.setDrugId(drugId);
        item.setDosage(new BigDecimal("1.000"));
        item.setTimesPerDay(1);
        return item;
    }

    private static Drug drug(Long id) {
        Drug drug = new Drug();
        drug.setId(id);
        drug.setName("阿司匹林");
        drug.setContraindications(List.of());
        return drug;
    }
}
