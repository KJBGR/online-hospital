package com.onlinehospital.service.review;

import com.onlinehospital.domain.enums.PrescriptionStatus;
import com.onlinehospital.domain.enums.ReviewDimension;
import com.onlinehospital.domain.enums.ReviewVerdict;
import com.onlinehospital.domain.enums.RiskLevel;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 各维度结论 → 处方处置。
 *
 * 这一层是纯函数，所以穷举。审方系统里最贵的 bug 是「跑挂了被当成通过」，
 * 而它只会在汇总这一步发生 —— 各维度各自都算对了，汇总规则写歪一样会放行。
 *
 * 维度分两类：必需维度缺结果补 ERROR（不放行），可选维度缺结果补 SKIPPED（不表态）。
 * 这两条混掉的后果是反的：前者会让审挂在无人察觉时放行，后者会让配置关掉的模型
 * 把每一张处方都推去人工。所以下面两类各有用例。
 */
class ReviewAggregatorTest {

    @Test
    @DisplayName("三维全过 → 通过，风险 NONE")
    void allPassApproves() {
        ReviewAggregator.Outcome outcome = ReviewAggregator.aggregate(List.of(
                result(ReviewDimension.INTERACTION, ReviewVerdict.PASS),
                result(ReviewDimension.DOSAGE, ReviewVerdict.PASS),
                result(ReviewDimension.INDICATION, ReviewVerdict.PASS)));

        assertThat(outcome.targetStatus()).isEqualTo(PrescriptionStatus.APPROVED);
        assertThat(outcome.riskLevel()).isEqualTo(RiskLevel.NONE);
    }

    @Test
    @DisplayName("任一维 BLOCK → 驳回，风险 BLOCK")
    void anyBlockRejects() {
        ReviewAggregator.Outcome outcome = ReviewAggregator.aggregate(List.of(
                result(ReviewDimension.INTERACTION, ReviewVerdict.BLOCK),
                result(ReviewDimension.DOSAGE, ReviewVerdict.PASS),
                result(ReviewDimension.INDICATION, ReviewVerdict.PASS)));

        assertThat(outcome.targetStatus()).isEqualTo(PrescriptionStatus.REJECTED);
        assertThat(outcome.riskLevel()).isEqualTo(RiskLevel.BLOCK);
    }

    @Test
    @DisplayName("有 WARN 无 BLOCK → 仍放行，但风险抬到 MEDIUM 让它进复核队列")
    void warnApprovesAtMediumRisk() {
        ReviewAggregator.Outcome outcome = ReviewAggregator.aggregate(List.of(
                result(ReviewDimension.INTERACTION, ReviewVerdict.WARN),
                result(ReviewDimension.DOSAGE, ReviewVerdict.PASS),
                result(ReviewDimension.INDICATION, ReviewVerdict.PASS)));

        assertThat(outcome.targetStatus()).isEqualTo(PrescriptionStatus.APPROVED);
        assertThat(outcome.riskLevel()).isEqualTo(RiskLevel.MEDIUM);
    }

    @Test
    @DisplayName("维度跑失败 → 既不放行也不驳回，留在待审转人工")
    void errorNeitherApprovesNorRejects() {
        ReviewAggregator.Outcome outcome = ReviewAggregator.aggregate(List.of(
                result(ReviewDimension.INTERACTION, ReviewVerdict.PASS),
                ReviewDimensionResult.failed(ReviewDimension.DOSAGE, 12, "数据库超时"),
                result(ReviewDimension.INDICATION, ReviewVerdict.PASS)));

        assertThat(outcome.targetStatus()).isEqualTo(PrescriptionStatus.PENDING_REVIEW);
        assertThat(outcome.riskLevel()).isEqualTo(RiskLevel.HIGH);
        // 绝对不能是 APPROVED —— 那就是「跑挂了当通过」
        assertThat(outcome.targetStatus()).isNotEqualTo(PrescriptionStatus.APPROVED);
    }

    @Test
    @DisplayName("ERROR 与 BLOCK 同时存在：走 ERROR 那条，不自动驳回")
    void errorWinsOverBlock() {
        // 拿 ReviewVerdict 的 ordinal 取最坏会得到 ERROR > BLOCK，看着结果一样，
        // 但语义完全相反：BLOCK 的处置是驳回，ERROR 的处置是转人工。
        // 一张审方跑挂的处方被自动驳回，医生改完重提还是跑挂，会一直卡住。
        ReviewAggregator.Outcome outcome = ReviewAggregator.aggregate(List.of(
                result(ReviewDimension.INTERACTION, ReviewVerdict.BLOCK),
                ReviewDimensionResult.failed(ReviewDimension.DOSAGE, 3, "线程池不可用"),
                result(ReviewDimension.INDICATION, ReviewVerdict.PASS)));

        assertThat(outcome.targetStatus()).isEqualTo(PrescriptionStatus.PENDING_REVIEW);
        assertThat(outcome.riskLevel()).isEqualTo(RiskLevel.HIGH);
    }

    @Test
    @DisplayName("少一个维度的结果 → 补 ERROR，绝不静默降成两维")
    void missingDimensionBecomesError() {
        ReviewAggregator.Outcome outcome = ReviewAggregator.aggregate(List.of(
                result(ReviewDimension.INTERACTION, ReviewVerdict.PASS),
                result(ReviewDimension.DOSAGE, ReviewVerdict.PASS)));

        assertThat(outcome.targetStatus()).isEqualTo(PrescriptionStatus.PENDING_REVIEW);
        assertThat(outcome.summary()).contains("INDICATION=ERROR");
    }

    @Test
    @DisplayName("结果整个为空：必需维度补 ERROR、可选维度补 SKIPPED，不放行")
    void emptyResultsNeverApprove() {
        ReviewAggregator.Outcome outcome = ReviewAggregator.aggregate(List.of());

        assertThat(outcome.targetStatus()).isEqualTo(PrescriptionStatus.PENDING_REVIEW);
        assertThat(outcome.riskLevel()).isEqualTo(RiskLevel.HIGH);
        // 跳过数必须与失败数分开报：模型没跑 ≠ 本地审方跑了但挂了
        assertThat(outcome.summary()).contains("失败=3");
        assertThat(outcome.summary()).contains("跳过=1");
        assertThat(outcome.summary()).contains("SEMANTIC=SKIPPED");
    }

    @Test
    @DisplayName("可选维度没返回结果 → 补 SKIPPED，仍然放行")
    void optionalDimensionMissingIsSkippedNotError() {
        // 三条必需维度都过了，语义维度没结果。这是最常见的正常形态
        // （app.llm.enabled=false 时语义维度按设计就不跑）。
        // 补 ERROR 的话，每一张处方都会停在待审 —— 审方系统直接不可用。
        ReviewAggregator.Outcome outcome = ReviewAggregator.aggregate(List.of(
                result(ReviewDimension.INTERACTION, ReviewVerdict.PASS),
                result(ReviewDimension.DOSAGE, ReviewVerdict.PASS),
                result(ReviewDimension.INDICATION, ReviewVerdict.PASS)));

        assertThat(outcome.targetStatus()).isEqualTo(PrescriptionStatus.APPROVED);
        assertThat(outcome.riskLevel()).isEqualTo(RiskLevel.NONE);
        assertThat(outcome.summary()).contains("SEMANTIC=SKIPPED");
        assertThat(outcome.summary()).contains("通过=3 警告=0 阻断=0 失败=0 跳过=1");
    }

    @Test
    @DisplayName("SKIPPED 不改变结论 —— 有 BLOCK 时照样驳回，不被 SKIPPED 拖成转人工")
    void skippedDoesNotDowngradeABlock() {
        // SKIPPED 排在 enum 最后，若判据是「取最坏」它就会被当成比 ERROR 还严重，
        // 于是驳回变成转人工。这条锁住「SKIPPED 对结论零影响」。
        ReviewAggregator.Outcome outcome = ReviewAggregator.aggregate(List.of(
                result(ReviewDimension.INTERACTION, ReviewVerdict.BLOCK),
                result(ReviewDimension.DOSAGE, ReviewVerdict.PASS),
                result(ReviewDimension.INDICATION, ReviewVerdict.PASS)));

        assertThat(outcome.targetStatus()).isEqualTo(PrescriptionStatus.REJECTED);
        assertThat(outcome.riskLevel()).isEqualTo(RiskLevel.BLOCK);
    }

    @Test
    @DisplayName("SKIPPED 不参与风险抬升：全是 PASS + 一条 SKIPPED 仍是 NONE，不是 MEDIUM")
    void skippedDoesNotRaiseRisk() {
        ReviewAggregator.Outcome outcome = ReviewAggregator.aggregate(List.of(
                result(ReviewDimension.INTERACTION, ReviewVerdict.PASS),
                result(ReviewDimension.DOSAGE, ReviewVerdict.PASS),
                result(ReviewDimension.INDICATION, ReviewVerdict.PASS),
                ReviewDimensionResult.skipped(ReviewDimension.SEMANTIC, 0, "模型未启用")));

        assertThat(outcome.riskLevel()).isEqualTo(RiskLevel.NONE);
    }

    @Test
    @DisplayName("null 结果列表同样不放行 —— 空指针不该变成放行")
    void nullResultsNeverApprove() {
        ReviewAggregator.Outcome outcome = ReviewAggregator.aggregate(null);

        assertThat(outcome.targetStatus()).isEqualTo(PrescriptionStatus.PENDING_REVIEW);
    }

    @Test
    @DisplayName("摘要带各维度结论，顺序固定（按 enum 序，不受并行完成顺序影响）")
    void summaryIsStableRegardlessOfArrivalOrder() {
        ReviewAggregator.Outcome outcome = ReviewAggregator.aggregate(List.of(
                result(ReviewDimension.INDICATION, ReviewVerdict.PASS),
                result(ReviewDimension.INTERACTION, ReviewVerdict.WARN),
                result(ReviewDimension.DOSAGE, ReviewVerdict.PASS)));

        // 各维度并行返回的顺序不确定，摘要必须稳定，否则每次审方落库的 review_summary 都不一样
        assertThat(outcome.summary())
                .contains("INTERACTION=WARN DOSAGE=PASS INDICATION=PASS SEMANTIC=SKIPPED");
        assertThat(outcome.summary()).contains("通过=2 警告=1 阻断=0 失败=0 跳过=1");
    }

    @Test
    @DisplayName("结果里混进 null 元素不炸，按缺失处理")
    void nullElementIsTreatedAsMissing() {
        ReviewAggregator.Outcome outcome = ReviewAggregator.aggregate(java.util.Arrays.asList(
                result(ReviewDimension.INTERACTION, ReviewVerdict.PASS),
                null,
                result(ReviewDimension.INDICATION, ReviewVerdict.PASS)));

        assertThat(outcome.targetStatus()).isEqualTo(PrescriptionStatus.PENDING_REVIEW);
        assertThat(outcome.summary()).contains("DOSAGE=ERROR");
    }

    private static ReviewDimensionResult result(ReviewDimension dimension, ReviewVerdict verdict) {
        return new ReviewDimensionResult(dimension, verdict, 0, List.of(Map.of("note", "test")), 1);
    }
}
