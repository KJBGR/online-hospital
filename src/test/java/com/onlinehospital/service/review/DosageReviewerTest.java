package com.onlinehospital.service.review;

import com.onlinehospital.domain.entity.Drug;
import com.onlinehospital.domain.entity.Prescription;
import com.onlinehospital.domain.entity.PrescriptionItem;
import com.onlinehospital.domain.enums.ReviewVerdict;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 剂量维度。
 *
 * 核心性质：**比不了的时候不许静默通过**。「没配日上限」「单位不一致」
 * 「每日次数为 0」这三种情况都算不出超限，直接跳过的话库里留下一条 PASS，
 * 而它和「真的比过且没超」长得一模一样 —— 这正是审方系统最不能有的形态。
 */
class DosageReviewerTest {

    private final DosageReviewer reviewer = new DosageReviewer();

    @Test
    @DisplayName("超日上限 → BLOCK")
    void overTheDailyLimitBlocks() {
        // 1g × 3 次 = 3g/日，上限 2g
        ReviewDimensionResult result = review(item("1.000", "g", 3), drug("2.000", "g"));

        assertThat(result.verdict()).isEqualTo(ReviewVerdict.BLOCK);
        assertThat(result.score()).isEqualTo(100);
        assertThat(result.detail().get(0)).containsEntry("dailyDose", new BigDecimal("3.000"));
    }

    @Test
    @DisplayName("恰好顶到上限：不阻断，但记 WARN —— 顶着上限就是一点余量都没有")
    void exactlyAtTheLimitWarnsWithoutBlocking() {
        // 1.000 × 2 = 2.000，上限 2.000，ratio 恰好 1.0
        assertThat(review(item("1.000", "g", 2), drug("2.000", "g")).verdict()).isEqualTo(ReviewVerdict.WARN);
    }

    @Test
    @DisplayName("到上限八成以上 → WARN")
    void approachingTheLimitWarns() {
        // 0.6 × 3 = 1.8 / 2.0 = 0.9
        assertThat(review(item("0.600", "g", 3), drug("2.000", "g")).verdict()).isEqualTo(ReviewVerdict.WARN);
    }

    @Test
    @DisplayName("正好八成 → PASS（阈值是不含的，ratio > 0.8 才警告）")
    void exactlyAtTheWarnThresholdPasses() {
        assertThat(review(item("0.800", "g", 1), drug("1.000", "g")).verdict()).isEqualTo(ReviewVerdict.PASS);
    }

    @Test
    @DisplayName("八成以下 → PASS")
    void wellUnderTheLimitPasses() {
        // 0.5 × 2 = 1.0 / 2.0 = 0.5
        assertThat(review(item("0.500", "g", 2), drug("2.000", "g")).verdict()).isEqualTo(ReviewVerdict.PASS);
    }

    @Test
    @DisplayName("药品没配日上限 → WARN，不是 PASS")
    void missingDailyLimitWarnsInsteadOfPassing() {
        ReviewDimensionResult result = review(item("1.000", "g", 3), drug(null, "g"));

        assertThat(result.verdict()).isEqualTo(ReviewVerdict.WARN);
        assertThat(result.detail().get(0)).containsEntry("note", "该药品未配置日上限，无法核对剂量");
    }

    @Test
    @DisplayName("处方单位与药品单位不一致 → WARN，不做 mg 比 mL 这种无意义比较")
    void unitMismatchWarns() {
        ReviewDimensionResult result = review(item("1.000", "mg", 3), drug("2.000", "g"));

        assertThat(result.verdict()).isEqualTo(ReviewVerdict.WARN);
        assertThat(String.valueOf(result.detail().get(0).get("note"))).contains("单位不一致");
    }

    @Test
    @DisplayName("单位大小写与空白不影响判定")
    void unitComparisonIsCaseInsensitive() {
        assertThat(review(item("0.500", " MG ", 1), drug("2.000", "mg")).verdict()).isEqualTo(ReviewVerdict.PASS);
    }

    @Test
    @DisplayName("每日次数为 0 → WARN。算出来的日剂量是 0，直接比必然「不超限」")
    void zeroTimesPerDayIsTheClassicFalsePass() {
        ReviewDimensionResult result = review(item("100.000", "g", 0), drug("2.000", "g"));

        assertThat(result.verdict()).isEqualTo(ReviewVerdict.WARN);
        assertThat(String.valueOf(result.detail().get(0).get("note"))).contains("每日次数异常");
    }

    @Test
    @DisplayName("药品查不到 → WARN，不静默跳过这一条")
    void unknownDrugWarns() {
        PrescriptionItem item = item("1.000", "g", 3);
        item.setDrugId(999L);
        ReviewContext context = new ReviewContext(new Prescription(), List.of(item), Map.of(), "头痛");

        ReviewDimensionResult result = reviewer.review(context);

        assertThat(result.verdict()).isEqualTo(ReviewVerdict.WARN);
        assertThat(String.valueOf(result.detail().get(0).get("note"))).contains("药品信息缺失");
    }

    @Test
    @DisplayName("多条明细取最坏结论，全部进明细（包括没问题的那些）")
    void worstItemWinsAndAllItemsAreListed() {
        Drug safe = drug("2.000", "g");
        safe.setId(1L);
        Drug risky = drug("2.000", "g");
        risky.setId(2L);
        risky.setName("华法林");

        PrescriptionItem item1 = item("0.500", "g", 2);
        item1.setDrugId(1L);
        PrescriptionItem item2 = item("1.000", "g", 3);
        item2.setDrugId(2L);

        ReviewContext context = new ReviewContext(new Prescription(), List.of(item1, item2),
                List.of(safe, risky).stream().collect(Collectors.toMap(Drug::getId, d -> d)), "头痛");

        ReviewDimensionResult result = reviewer.review(context);

        assertThat(result.verdict()).isEqualTo(ReviewVerdict.BLOCK);
        // 药师要看到「算过哪些数」，而不是只看到命中项
        assertThat(result.detail()).hasSize(2);
    }

    @Test
    @DisplayName("空处方：维度正常返回 PASS 而不是抛异常")
    void emptyPrescriptionIsNotAnExceptionHere() {
        ReviewContext context = new ReviewContext(new Prescription(), List.of(), Map.of(), "头痛");

        assertThat(reviewer.review(context).verdict()).isEqualTo(ReviewVerdict.PASS);
    }

    private ReviewDimensionResult review(PrescriptionItem item, Drug drug) {
        drug.setId(item.getDrugId());
        return reviewer.review(new ReviewContext(new Prescription(), List.of(item),
                Map.of(drug.getId(), drug), "头痛"));
    }

    private static PrescriptionItem item(String dosage, String unit, int timesPerDay) {
        PrescriptionItem item = new PrescriptionItem();
        item.setDrugId(1L);
        item.setDosage(new BigDecimal(dosage));
        item.setDosageUnit(unit);
        item.setFrequency("TID");
        item.setTimesPerDay(timesPerDay);
        item.setDurationDays(3);
        item.setRoute("口服");
        item.setQuantity(9);
        return item;
    }

    private static Drug drug(String maxDailyDose, String doseUnit) {
        Drug drug = new Drug();
        drug.setId(1L);
        drug.setName("阿司匹林");
        drug.setCode("D1");
        drug.setGenericName("阿司匹林");
        drug.setCategory("解热镇痛");
        drug.setSpec("100mg");
        drug.setMaxDailyDose(maxDailyDose == null ? null : new BigDecimal(maxDailyDose));
        drug.setDoseUnit(doseUnit);
        drug.setContraindications(List.of());
        return drug;
    }
}
