package com.onlinehospital.service.review;

import com.onlinehospital.domain.enums.PrescriptionStatus;
import com.onlinehospital.domain.enums.ReviewDimension;
import com.onlinehospital.domain.enums.ReviewVerdict;
import com.onlinehospital.domain.enums.RiskLevel;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 各维度结论 → 处方处置。纯函数，不碰数据库，方便穷举。
 *
 * <b>判定按显式规则，不按 {@code ReviewVerdict} 的 ordinal 取最坏。</b>
 * ordinal 顺序是 PASS &lt; WARN &lt; BLOCK &lt; ERROR &lt; SKIPPED，拿它取 max 会把 ERROR 当成
 * 「比 BLOCK 还严重于是驳回」——而 ERROR 的正确处置恰恰不是驳回：
 * 驳回是「审出了风险」，ERROR 是「根本没审」，两者对药师的含义完全不同。
 * 一张审方系统跑挂了的处方被自动驳回，医生改完重提还是跑挂，会一直卡住。
 * SKIPPED 排在最后只是为了不动前面几位的序号，它对结论**没有任何影响**。
 */
public final class ReviewAggregator {

    private ReviewAggregator() {
    }

    /**
     * @param targetStatus 处方应被推进到的状态；若与当前状态相同则调用方不做迁移
     * @param riskLevel    落库的综合风险等级
     * @param summary      给人看的一句话
     */
    public record Outcome(PrescriptionStatus targetStatus, RiskLevel riskLevel, String summary) {
    }

    public static Outcome aggregate(List<ReviewDimensionResult> results) {
        Map<ReviewDimension, ReviewDimensionResult> byDimension = new EnumMap<>(ReviewDimension.class);
        if (results != null) {
            for (ReviewDimensionResult result : results) {
                if (result != null && result.dimension() != null) {
                    byDimension.put(result.dimension(), result);
                }
            }
        }

        // 缺维度 = 该维度没出结论。补一条 ERROR 而不是忽略 ——
        // 忽略的话必需维度会静默退化，而外部只看到一条 APPROVED。
        //
        // 可选维度（走模型的那个）缺结果时补 SKIPPED：它的缺席大多不是故障，
        // 而是配置关掉或被有意跳过；补 ERROR 会让每一张处方都转人工。
        // 真的调挂了不会走到这里 —— 那种情况下维度自己会返回 ERROR。
        List<ReviewDimensionResult> complete = new ArrayList<>();
        for (ReviewDimension dimension : ReviewDimension.values()) {
            ReviewDimensionResult result = byDimension.get(dimension);
            if (result != null) {
                complete.add(result);
            } else if (dimension.required()) {
                complete.add(ReviewDimensionResult.failed(dimension, 0, "该维度未返回结果"));
            } else {
                complete.add(ReviewDimensionResult.skipped(dimension, 0, "该维度未返回结果"));
            }
        }

        boolean anyError = complete.stream().anyMatch(r -> r.verdict() == ReviewVerdict.ERROR);
        boolean anyBlock = complete.stream().anyMatch(r -> r.verdict() == ReviewVerdict.BLOCK);
        boolean anyWarn = complete.stream().anyMatch(r -> r.verdict() == ReviewVerdict.WARN);

        String summary = summarize(complete);

        if (anyError) {
            // 不放行也不驳回：留在 PENDING_REVIEW 转人工/重跑。
            // BLOCK 与 ERROR 同时存在时也走这条 —— 审挂了的结论不足以下驳回的决定。
            return new Outcome(PrescriptionStatus.PENDING_REVIEW, RiskLevel.HIGH, summary);
        }
        if (anyBlock) {
            return new Outcome(PrescriptionStatus.REJECTED, RiskLevel.BLOCK, summary);
        }
        if (anyWarn) {
            // 警告放行：WARN 的定义就是「有风险但可接受」。风险等级抬到 MEDIUM 让它进药师的复核队列，
            // 而不是把每一位有轻微相互作用的病人都拦下来。
            return new Outcome(PrescriptionStatus.APPROVED, RiskLevel.MEDIUM, summary);
        }
        return new Outcome(PrescriptionStatus.APPROVED, RiskLevel.NONE, summary);
    }

    private static String summarize(List<ReviewDimensionResult> results) {
        long pass = results.stream().filter(r -> r.verdict() == ReviewVerdict.PASS).count();
        long warn = results.stream().filter(r -> r.verdict() == ReviewVerdict.WARN).count();
        long block = results.stream().filter(r -> r.verdict() == ReviewVerdict.BLOCK).count();
        long error = results.stream().filter(r -> r.verdict() == ReviewVerdict.ERROR).count();
        long skipped = results.stream().filter(r -> r.verdict() == ReviewVerdict.SKIPPED).count();

        String perDimension = results.stream()
                .sorted(Comparator.comparing(ReviewDimensionResult::dimension))
                .map(r -> r.dimension().name() + "=" + r.verdict().name())
                .collect(Collectors.joining(" "));

        // 跳过数必须单独报。混进「通过」是把没跑读成没问题，
        // 混进「失败」是让正常的配置关变成故障 —— 两种都不行，所以它是第五个数。
        return String.format("审方：通过=%d 警告=%d 阻断=%d 失败=%d 跳过=%d；%s",
                pass, warn, block, error, skipped, perDimension);
    }
}
