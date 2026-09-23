package com.onlinehospital.service.review;

import com.onlinehospital.domain.entity.Drug;
import com.onlinehospital.domain.entity.PrescriptionItem;
import com.onlinehospital.domain.enums.ReviewDimension;
import com.onlinehospital.domain.enums.ReviewVerdict;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 剂量维度：逐条把「单次剂量 × 每日次数」与药品的日上限比。
 *
 * <b>比不了的时候不许静默通过。</b>下面三种情况都不产生「超限」这个结论，
 * 但一律记 WARN 并写明原因，而不是跳过：
 *   1. 药品没配日上限（{@code max_daily_dose} 为 NULL）
 *   2. 处方单位与药品单位不一致（mg 比 mL 是没有意义的比较）
 *   3. 每日次数 ≤ 0（算出来的日剂量是 0，直接比必然「不超限」——最典型的假通过）
 * 跳过的话，读侧看到的是一条 PASS，而它和「真的比过且没超」长得一模一样。
 */
@Component
public class DosageReviewer implements DimensionReviewer {

    /** 超过日上限即阻断。等于上限不阻断 —— 那正是说明书上的用法用量。 */
    private static final BigDecimal BLOCK_RATIO = BigDecimal.ONE;
    /**
     * 到上限八成即警告。**恰好等于上限落在这一档**（ratio 1.0 &gt; 0.8）：
     * 不阻断是因为它合规，警告是因为它一点余量都没有，医生该知道。
     * 阈值不含：0.8 整算 PASS，写成 &gt;= 会让一整档药无谓地进复核队列。
     */
    private static final BigDecimal WARN_RATIO = new BigDecimal("0.8");

    @Override
    public ReviewDimension dimension() {
        return ReviewDimension.DOSAGE;
    }

    @Override
    public ReviewDimensionResult review(ReviewContext context) {
        long startedAt = System.currentTimeMillis();
        List<Map<String, Object>> detail = new ArrayList<>();
        ReviewVerdict worst = ReviewVerdict.PASS;
        int worstScore = 0;

        for (PrescriptionItem item : context.items()) {
            Drug drug = context.drugs().get(item.getDrugId());
            if (drug == null) {
                // 药品被删了或 id 对不上：查不到上限就无从判定，记 WARN
                worst = worse(worst, ReviewVerdict.WARN);
                worstScore = Math.max(worstScore, 20);
                detail.add(entry(item, drug, null, null, "药品信息缺失，无法核对剂量"));
                continue;
            }

            Map<String, Object> problem = precheck(item, drug);
            if (problem != null) {
                worst = worse(worst, ReviewVerdict.WARN);
                worstScore = Math.max(worstScore, 20);
                detail.add(problem);
                continue;
            }

            BigDecimal daily = item.getDosage().multiply(BigDecimal.valueOf(item.getTimesPerDay()));
            BigDecimal ratio = daily.divide(drug.getMaxDailyDose(), 4, RoundingMode.HALF_UP);

            ReviewVerdict verdict;
            if (ratio.compareTo(BLOCK_RATIO) > 0) {
                verdict = ReviewVerdict.BLOCK;
            } else if (ratio.compareTo(WARN_RATIO) > 0) {
                verdict = ReviewVerdict.WARN;
            } else {
                verdict = ReviewVerdict.PASS;
            }

            worst = worse(worst, verdict);
            int score = ratio.multiply(BigDecimal.valueOf(100)).min(BigDecimal.valueOf(100)).intValue();
            worstScore = Math.max(worstScore, score);

            // 没超限的药也记一条明细：药师要看到「算过哪些数」，而不是只看到命中项
            detail.add(entry(item, drug, daily, ratio, null));
        }

        return new ReviewDimensionResult(ReviewDimension.DOSAGE, worst, worstScore, detail,
                System.currentTimeMillis() - startedAt);
    }

    /** 返回非 null 表示这条无法比对，调用方按 WARN 记。 */
    private static Map<String, Object> precheck(PrescriptionItem item, Drug drug) {
        if (drug.getMaxDailyDose() == null || drug.getDoseUnit() == null) {
            return entry(item, drug, null, null, "该药品未配置日上限，无法核对剂量");
        }
        if (item.getTimesPerDay() == null || item.getTimesPerDay() <= 0) {
            return entry(item, drug, null, null, "每日次数异常（" + item.getTimesPerDay() + "），日剂量无法计算");
        }
        if (!normalize(item.getDosageUnit()).equals(normalize(drug.getDoseUnit()))) {
            return entry(item, drug, null, null,
                    "单位不一致（处方 " + item.getDosageUnit() + " / 药品 " + drug.getDoseUnit() + "），不可直接比较");
        }
        return null;
    }

    private static Map<String, Object> entry(PrescriptionItem item, Drug drug,
                                             BigDecimal daily, BigDecimal ratio, String note) {
        Map<String, Object> hit = new HashMap<>();
        hit.put("drugId", item.getDrugId());
        hit.put("drugName", drug == null ? ("#" + item.getDrugId()) : drug.getName());
        hit.put("dosage", item.getDosage());
        hit.put("dosageUnit", item.getDosageUnit());
        hit.put("timesPerDay", item.getTimesPerDay());
        hit.put("dailyDose", daily);
        hit.put("maxDailyDose", drug == null ? null : drug.getMaxDailyDose());
        hit.put("ratio", ratio);
        if (note != null) {
            hit.put("note", note);
        }
        return hit;
    }

    private static String normalize(String unit) {
        return unit == null ? "" : unit.trim().toLowerCase();
    }

    private static ReviewVerdict worse(ReviewVerdict a, ReviewVerdict b) {
        return a.ordinal() >= b.ordinal() ? a : b;
    }
}
