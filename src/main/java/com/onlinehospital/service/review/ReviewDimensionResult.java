package com.onlinehospital.service.review;

import com.onlinehospital.domain.enums.ReviewDimension;
import com.onlinehospital.domain.enums.ReviewVerdict;

import java.util.List;
import java.util.Map;

/**
 * 单个维度的审核结论。
 *
 * {@code verdict} 而不是 {@code passed} 布尔：各维度里「跑失败」必须与「通过」分开，
 * 布尔类型表达不了这些状态，用它会逼着调用方把 ERROR 塞进 false 或 true 的某一侧 ——
 * 塞进 true 就是审方系统最不能出的一类错（失败当通过放行）。
 */
public record ReviewDimensionResult(ReviewDimension dimension,
                                    ReviewVerdict verdict,
                                    int score,
                                    List<Map<String, Object>> detail,
                                    long latencyMs) {

    /**
     * 维度自身失败（超时、异常、线程池拒绝）。
     *
     * 与「命中风险所以阻断」共用 BLOCK 是不行的：BLOCK 是审核跑出了结论，
     * ERROR 是压根没跑出结论，前者药师看明细就能复核，后者必须重跑或人工兜。
     */
    public static ReviewDimensionResult failed(ReviewDimension dimension, long latencyMs, String reason) {
        return new ReviewDimensionResult(dimension, ReviewVerdict.ERROR, 0,
                List.of(Map.of("error", reason)), latencyMs);
    }

    /**
     * 维度按设计没跑。**它不是失败，也不是通过** —— 明细里必须写清为什么没跑，
     * 否则半年后看到一行 SKIPPED，没人能判断当时是配置关的还是被跳过的。
     */
    public static ReviewDimensionResult skipped(ReviewDimension dimension, long latencyMs, String reason) {
        return new ReviewDimensionResult(dimension, ReviewVerdict.SKIPPED, 0,
                List.of(Map.of("skipped", reason)), latencyMs);
    }
}
