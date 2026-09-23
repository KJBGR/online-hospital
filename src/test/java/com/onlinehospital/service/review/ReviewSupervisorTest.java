package com.onlinehospital.service.review;

import com.onlinehospital.domain.entity.Prescription;
import com.onlinehospital.domain.enums.PrescriptionStatus;
import com.onlinehospital.domain.enums.ReviewDimension;
import com.onlinehospital.domain.enums.ReviewVerdict;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 审方调度策略：阶段顺序、闸门、预算、失败隔离。
 *
 * <b>这个测试类不 mock 任何仓储</b>，而同样这些性质原先是在
 * {@code PrescriptionReviewServiceTest} 里测的 —— 那时为了测「语义段有自己的预算」
 * 得先 mock 掉六个仓储，于是写出来的其实不是调度测试。策略从用例里分出来之后，
 * 这里只喂一个 {@link ReviewContext} 进去、拿一串结果出来。
 *
 * 三条硬性质：
 * <ol>
 *   <li><b>每个已声明的维度都有一条结果</b>。缺行在下游有两种解释（没跑 / 跑了没结论），
 *       而它们对药师的含义完全相反，所以任何路径都不许让行消失。</li>
 *   <li><b>预算按批算，不按 agent 算</b>。按 agent 算的话最坏是 N×预算，
 *       而这个预算存在的意义就是给整批设一个上限。</li>
 *   <li><b>互不牵连</b>：一个 agent 挂掉不许影响同批其他 agent，一个阶段超时不许吃掉下个阶段的预算。</li>
 * </ol>
 */
class ReviewSupervisorTest {

    private ExecutorService executor;

    @BeforeEach
    void setUp() {
        executor = Executors.newFixedThreadPool(8);
    }

    @AfterEach
    void tearDown() {
        executor.shutdownNow();
    }

    // ---------------------------------------------------------------- 结果完整性

    @Test
    @DisplayName("正常跑：每个已声明的维度都有一条结果，顺序与声明一致")
    void everyDeclaredDimensionGetsARowInDeclarationOrder() {
        List<ReviewDimensionResult> results = supervisor(
                local(FakeAgent.passing(ReviewDimension.INTERACTION), FakeAgent.passing(ReviewDimension.DOSAGE),
                        FakeAgent.passing(ReviewDimension.INDICATION)),
                semantic(FakeAgent.passing(ReviewDimension.SEMANTIC)))
                .run(context());

        // 顺序固定，落库顺序才稳定；并行返回的顺序本身是不确定的
        assertThat(results).extracting(ReviewDimensionResult::dimension).containsExactly(
                ReviewDimension.INTERACTION, ReviewDimension.DOSAGE, ReviewDimension.INDICATION,
                ReviewDimension.SEMANTIC);
        assertThat(results).allSatisfy(r -> assertThat(r.verdict()).isEqualTo(ReviewVerdict.PASS));
    }

    @Test
    @DisplayName("没声明 agent 的阶段直接跳过，不为它凭空造一行 SKIPPED")
    void anEmptyPhaseProducesNothing() {
        List<ReviewDimensionResult> results = supervisor(
                local(FakeAgent.passing(ReviewDimension.INTERACTION), FakeAgent.passing(ReviewDimension.DOSAGE),
                        FakeAgent.passing(ReviewDimension.INDICATION)),
                semantic())
                .run(context());

        // SEMANTIC 那一行由 ReviewAggregator 按「可选维度缺结果」补，
        // 那是汇总层的职责；调度器只管把声明过的 agent 跑出结果来。
        assertThat(results).extracting(ReviewDimensionResult::dimension)
                .containsExactly(ReviewDimension.INTERACTION, ReviewDimension.DOSAGE, ReviewDimension.INDICATION);
    }

    @Test
    @DisplayName("agent 抛异常 → 变成带原因的 ERROR，而不是从结果里消失")
    void anAgentThatThrowsBecomesAnErrorNotAMissingRow() {
        FakeAgent boom = FakeAgent.of(ReviewDimension.DOSAGE, context -> {
            throw new IllegalStateException("数据库连接断了");
        });

        List<ReviewDimensionResult> results = supervisor(
                local(FakeAgent.passing(ReviewDimension.INTERACTION), boom,
                        FakeAgent.passing(ReviewDimension.INDICATION)),
                semantic(FakeAgent.passing(ReviewDimension.SEMANTIC)))
                .run(context());

        ReviewDimensionResult failed = byDimension(results, ReviewDimension.DOSAGE);
        assertThat(failed.verdict()).isEqualTo(ReviewVerdict.ERROR);
        // 异常类名必须留下 —— 只记一句「维度失败」等于没记
        assertThat(String.valueOf(failed.detail().get(0).get("error")))
                .contains("IllegalStateException").contains("数据库连接断了");
    }

    @Test
    @DisplayName("线程池已关闭 → 整批 ERROR，而不是返回空结果")
    void aShutDownExecutorFailsTheWholePhaseInsteadOfReturningNothing() {
        executor.shutdownNow();

        List<ReviewDimensionResult> results = supervisor(
                local(FakeAgent.passing(ReviewDimension.INTERACTION), FakeAgent.passing(ReviewDimension.DOSAGE),
                        FakeAgent.passing(ReviewDimension.INDICATION)))
                .run(context());

        // 空结果汇总之后是「没有任何风险发现」—— 那是审方系统最不能出的一类错
        assertThat(results).hasSize(3);
        assertThat(results).allSatisfy(r -> assertThat(r.verdict()).isEqualTo(ReviewVerdict.ERROR));
        assertThat(String.valueOf(results.get(0).detail().get(0).get("error"))).contains("线程池不可用");
    }

    // ---------------------------------------------------------------- 闸门

    @Test
    @DisplayName("前序阶段 BLOCK → 后一阶段整段不跑，且每个 agent 都留下 SKIPPED 与原因")
    void theGateSkipsThePhaseAndRecordsWhy() {
        AtomicBoolean invoked = new AtomicBoolean(false);
        DimensionReviewer semantic = FakeAgent.of(ReviewDimension.SEMANTIC, context -> {
            invoked.set(true);
            return FakeAgent.pass(ReviewDimension.SEMANTIC);
        });

        List<ReviewDimensionResult> results = supervisor(
                local(FakeAgent.blocking(ReviewDimension.INTERACTION), FakeAgent.passing(ReviewDimension.DOSAGE),
                        FakeAgent.passing(ReviewDimension.INDICATION)),
                semantic(semantic))
                .run(context());

        assertThat(invoked).as("结论已经定了，再花一次模型调用毫无意义").isFalse();
        ReviewDimensionResult skipped = byDimension(results, ReviewDimension.SEMANTIC);
        assertThat(skipped.verdict())
                .as("按设计没跑，不是跑挂了 —— 记 ERROR 会把这个正常行为变成一次转人工")
                .isEqualTo(ReviewVerdict.SKIPPED);
        assertThat(String.valueOf(skipped.detail().get(0).get("skipped")))
                // 必须写明是谁给出了决定性结论：只写「前序已定论」排障时判断不了当时发生了什么
                .contains("INTERACTION=BLOCK").contains("不再消耗一次模型调用");
    }

    @Test
    @DisplayName("前序阶段 ERROR（结果形态，非异常）同样拦下后一阶段")
    void anErrorResultAlsoTripsTheGate() {
        List<ReviewDimensionResult> results = supervisor(
                local(FakeAgent.passing(ReviewDimension.INTERACTION),
                        FakeAgent.erroring(ReviewDimension.DOSAGE, "查询超时"),
                        FakeAgent.passing(ReviewDimension.INDICATION)),
                semantic(FakeAgent.passing(ReviewDimension.SEMANTIC)))
                .run(context());

        assertThat(byDimension(results, ReviewDimension.SEMANTIC).verdict()).isEqualTo(ReviewVerdict.SKIPPED);
    }

    @Test
    @DisplayName("WARN 不触发闸门 —— 有警告不等于有结论")
    void warnDoesNotTripTheGate() {
        List<ReviewDimensionResult> results = supervisor(
                local(FakeAgent.warning(ReviewDimension.INTERACTION, "轻微相互作用"),
                        FakeAgent.passing(ReviewDimension.DOSAGE), FakeAgent.passing(ReviewDimension.INDICATION)),
                semantic(FakeAgent.passing(ReviewDimension.SEMANTIC)))
                .run(context());

        // WARN 时结论还在 WARN 那一档，语义维度完全可能把它抬到 BLOCK，所以必须跑
        assertThat(byDimension(results, ReviewDimension.SEMANTIC).verdict()).isEqualTo(ReviewVerdict.PASS);
    }

    @Test
    @DisplayName("ALWAYS 闸门不受前序结论影响：本地那批有 BLOCK 也照跑")
    void theAlwaysGateIgnoresEarlierVerdicts() {
        List<ReviewDimensionResult> results = supervisor(
                local(FakeAgent.blocking(ReviewDimension.INTERACTION), FakeAgent.passing(ReviewDimension.DOSAGE)))
                .run(context());

        // 本地三个维度之间没有依赖：剂量维不该因为相互作用维命中了禁忌就不算
        assertThat(byDimension(results, ReviewDimension.DOSAGE).verdict()).isEqualTo(ReviewVerdict.PASS);
    }

    @Test
    @DisplayName("跳过整段不会让结论变得更宽松：跳过的阶段在汇总那层等于没说话")
    void skippingNeverMakesTheOutcomeMorePermissive() {
        List<ReviewDimensionResult> results = supervisor(
                local(FakeAgent.blocking(ReviewDimension.INTERACTION), FakeAgent.passing(ReviewDimension.DOSAGE),
                        FakeAgent.passing(ReviewDimension.INDICATION)),
                semantic(FakeAgent.passing(ReviewDimension.SEMANTIC)))
                .run(context());

        // 把跳过那一行换成一个 PASS，结论一模一样 —— 这正是 SKIPPED 在汇总层被完全忽略的意思。
        // 若哪天有人让 SKIPPED 参与判定，这条会红。
        PrescriptionStatus skipped = ReviewAggregator.aggregate(results).targetStatus();
        PrescriptionStatus asIfPassed = ReviewAggregator.aggregate(results.stream()
                .map(r -> r.dimension() == ReviewDimension.SEMANTIC ? FakeAgent.pass(ReviewDimension.SEMANTIC) : r)
                .toList()).targetStatus();

        assertThat(skipped).isEqualTo(PrescriptionStatus.REJECTED);
        assertThat(skipped).isNotEqualTo(PrescriptionStatus.APPROVED);
        assertThat(asIfPassed).isEqualTo(skipped);
    }

    // ---------------------------------------------------------------- 预算

    @Test
    @DisplayName("预算是这一批的整体上限：三个都卡住时一起在 250ms 到点，不是各等 250ms")
    void theBudgetIsPerBatchNotPerAgent() {
        CountDownLatch release = new CountDownLatch(1);
        List<DimensionReviewer> allHanging = List.of(
                FakeAgent.hanging(ReviewDimension.INTERACTION, release),
                FakeAgent.hanging(ReviewDimension.DOSAGE, release),
                FakeAgent.hanging(ReviewDimension.INDICATION, release));

        long startedAt = System.currentTimeMillis();
        List<ReviewDimensionResult> results = supervisor(local(250, allHanging)).run(context());
        long elapsed = System.currentTimeMillis() - startedAt;
        release.countDown();

        assertThat(results).allSatisfy(r -> {
            assertThat(r.verdict()).isEqualTo(ReviewVerdict.ERROR);
            assertThat(String.valueOf(r.detail().get(0).get("error")))
                    .contains("维度超时未返回").contains("上限 250ms");
        });
        // 按 agent 各算一遍的话最坏是 750ms；整体上限意味着三个一起被取消
        assertThat(elapsed).as("整批应在预算附近结束，实际 %dms", elapsed).isLessThan(700);
    }

    @Test
    @DisplayName("阶段之间预算独立：前一阶段把预算用光，不影响后一阶段")
    void phasesDoNotShareTheirBudget() {
        CountDownLatch release = new CountDownLatch(1);
        ReviewSupervisor supervisor = new ReviewSupervisor(List.of(
                // 本地阶段预算只有 200ms，且这个 agent 会卡满它
                local(200, List.of(FakeAgent.hanging(ReviewDimension.INTERACTION, release))),
                // 语义阶段用 ALWAYS，否则前一阶段的 ERROR 会把闸门关上，测不出预算独立这件事
                new ReviewPhase("语义审方", List.of(FakeAgent.passing(ReviewDimension.SEMANTIC)), 3000,
                        ReviewPhase.PhaseGate.ALWAYS)), executor);

        List<ReviewDimensionResult> results = supervisor.run(context());
        release.countDown();

        assertThat(byDimension(results, ReviewDimension.INTERACTION).verdict()).isEqualTo(ReviewVerdict.ERROR);
        // 共用一份预算的话，本地那段耗尽之后语义这段会立刻被取消
        assertThat(byDimension(results, ReviewDimension.SEMANTIC).verdict()).isEqualTo(ReviewVerdict.PASS);
    }

    @Test
    @DisplayName("同批里一个卡住不牵连同批其他 agent")
    void oneHangingAgentDoesNotAffectItsPeers() {
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger finished = new AtomicInteger();

        List<ReviewDimensionResult> results = supervisor(local(
                FakeAgent.hanging(ReviewDimension.INTERACTION, release),
                FakeAgent.of(ReviewDimension.DOSAGE, context -> {
                    finished.incrementAndGet();
                    return FakeAgent.pass(ReviewDimension.DOSAGE);
                }),
                FakeAgent.of(ReviewDimension.INDICATION, context -> {
                    finished.incrementAndGet();
                    return FakeAgent.pass(ReviewDimension.INDICATION);
                }))).run(context());
        release.countDown();

        assertThat(byDimension(results, ReviewDimension.INTERACTION).verdict()).isEqualTo(ReviewVerdict.ERROR);
        assertThat(finished).hasValue(2);
        assertThat(byDimension(results, ReviewDimension.DOSAGE).verdict()).isEqualTo(ReviewVerdict.PASS);
        assertThat(byDimension(results, ReviewDimension.INDICATION).verdict()).isEqualTo(ReviewVerdict.PASS);
    }

    // ---------------------------------------------------------------- 辅助

    private ReviewSupervisor supervisor(ReviewPhase... phases) {
        return new ReviewSupervisor(List.of(phases), executor);
    }

    private static ReviewPhase local(DimensionReviewer... agents) {
        return local(1500, List.of(agents));
    }

    private static ReviewPhase local(long budgetMs, List<DimensionReviewer> agents) {
        return new ReviewPhase("本地维度", agents, budgetMs, ReviewPhase.PhaseGate.ALWAYS);
    }

    private static ReviewPhase semantic(DimensionReviewer... agents) {
        return new ReviewPhase("语义审方", List.of(agents), 3000,
                ReviewPhase.PhaseGate.UNLESS_ALREADY_DECIDED, "不再消耗一次模型调用");
    }

    private static ReviewContext context() {
        return new ReviewContext(new Prescription(), List.of(), Map.of(), "头痛");
    }

    private static ReviewDimensionResult byDimension(List<ReviewDimensionResult> results,
                                                     ReviewDimension dimension) {
        List<ReviewDimensionResult> matches = new ArrayList<>();
        for (ReviewDimensionResult result : results) {
            if (result.dimension() == dimension) {
                matches.add(result);
            }
        }
        assertThat(matches).as("每个已声明的维度都该恰好有一条结果").hasSize(1);
        return matches.get(0);
    }
}
