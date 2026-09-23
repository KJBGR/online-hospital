package com.onlinehospital.service.review;

import com.onlinehospital.domain.enums.ReviewDimension;
import com.onlinehospital.domain.enums.ReviewVerdict;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/**
 * 测试用的审方 agent：行为由一个函数给定。
 *
 * 单独成一个文件而不是各测试类里各写一份私有内部类，是因为现在有两个使用者
 * （调度策略的测试与整个用例的测试），而两份替身一旦漂移，两边测的就不是同一件事了 ——
 * 比如一边的 {@code blocking()} 带明细、另一边不带，某个断言就只在一边成立。
 *
 * 这里放的只是**构造替身**的语法糖，不放任何断言：断言属于各自的测试类。
 */
final class FakeAgent implements DimensionReviewer {

    private final ReviewDimension dimension;
    private final Function<ReviewContext, ReviewDimensionResult> behavior;

    private FakeAgent(ReviewDimension dimension, Function<ReviewContext, ReviewDimensionResult> behavior) {
        this.dimension = dimension;
        this.behavior = behavior;
    }

    /** 任意行为。需要构造特定形态（抛异常、卡住、返回怪东西）时用它。 */
    static FakeAgent of(ReviewDimension dimension, Function<ReviewContext, ReviewDimensionResult> behavior) {
        return new FakeAgent(dimension, behavior);
    }

    static FakeAgent passing(ReviewDimension dimension) {
        return of(dimension, context -> pass(dimension));
    }

    static FakeAgent warning(ReviewDimension dimension, String note) {
        return of(dimension, context -> new ReviewDimensionResult(
                dimension, ReviewVerdict.WARN, 40, List.of(Map.of("note", note)), 3));
    }

    static FakeAgent blocking(ReviewDimension dimension) {
        return of(dimension, context -> new ReviewDimensionResult(
                dimension, ReviewVerdict.BLOCK, 100, List.of(Map.of("severity", "MAJOR")), 2));
    }

    /** 直接返回 ERROR 结果（不是抛异常）—— 「跑完了但没结论」与「跑挂了」是两条路径。 */
    static FakeAgent erroring(ReviewDimension dimension, String reason) {
        return of(dimension, context -> ReviewDimensionResult.failed(dimension, 5, reason));
    }

    /** 卡住直到被 cancel 打断。用来测预算。 */
    static FakeAgent hanging(ReviewDimension dimension, CountDownLatch release) {
        return of(dimension, context -> {
            hang(release);
            return pass(dimension);
        });
    }

    static ReviewDimensionResult pass(ReviewDimension dimension) {
        return new ReviewDimensionResult(dimension, ReviewVerdict.PASS, 0, List.of(Map.of("note", "ok")), 1);
    }

    @Override
    public ReviewDimension dimension() {
        return dimension;
    }

    @Override
    public ReviewDimensionResult review(ReviewContext context) {
        return behavior.apply(context);
    }

    /**
     * 卡住直到被 cancel 打断。
     *
     * 不重设中断标志是刻意的：这是测试替身，重设之后线程会带着中断状态回到池里，
     * 影响同一用例里的后续任务。生产实现当然要重设 —— 那是 {@code ReviewSupervisor.safeReview} 那边的事。
     */
    static void hang(CountDownLatch release) {
        try {
            release.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException ex) {
            // 预期路径：invokeAll 到点会 cancel 未完成的任务
        }
    }
}
