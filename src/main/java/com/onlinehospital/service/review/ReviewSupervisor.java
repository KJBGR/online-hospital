package com.onlinehospital.service.review;

import com.onlinehospital.domain.enums.ReviewDimension;
import com.onlinehospital.domain.enums.ReviewVerdict;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/**
 * 审方调度器：按 {@link ReviewPhase} 声明依次驱动各维度 agent，产出**每个已声明维度的一条结果**。
 *
 * <b>它只管调度，不碰数据库。</b>上下文由调用方载入后传进来，落库由调用方拿结果去写。
 * 这条界线是为了让调度策略能独立测：原先它埋在 {@code PrescriptionReviewService} 里，
 * 要测「语义段有自己的预算」得先 mock 掉六个仓储，于是那类测试写的其实不是调度。
 *
 * <b>最后那句话是这个类唯一的硬承诺：每个已声明的维度都有一条结果。</b>
 * 无论是跑出来的、被闸门拦下的、超时的、抛异常的、还是线程池已经关掉的，
 * 都必须落一条行出来。因为「这一维没出现在结果里」在下游只有两种解释
 * （没跑 vs. 跑了没结论），而它们对药师的含义完全相反 —— 结果是缺失的那一维
 * 会被 {@link ReviewAggregator} 按「未返回结果」补成 ERROR 或 SKIPPED，
 * 那时真正的原因（超时？闸门拦下？）就丢了。
 *
 * <b>失败路径是这个类的主要设计内容。</b>审方系统最不能出的一类错是
 * 「某个维度跑挂了，处方以全维度通过的姿态放行」。所以：
 *   - 维度抛异常 → ERROR（{@link ReviewDimensionResult#failed}），不吞、不降级成 PASS
 *   - 维度超时 → ERROR，并且显式 cancel，不让它继续占着线程和连接
 *   - 线程池已关闭 → 全部 ERROR，而不是返回一份空结果让上层以为「没查出问题」
 */
public class ReviewSupervisor {

    private static final Logger log = LoggerFactory.getLogger(ReviewSupervisor.class);

    private final List<ReviewPhase> phases;
    private final ExecutorService executor;

    public ReviewSupervisor(List<ReviewPhase> phases, ExecutorService executor) {
        this.phases = List.copyOf(phases);
        this.executor = executor;
    }

    /**
     * 依次跑过所有阶段。
     *
     * 阶段是**串行**的：后一个阶段的闸门要看前一个阶段的结论，而闸门看不全的话
     * 判据就是错的。这一点和「阶段内部并行」并不矛盾 —— 阶段内部各 agent 之间
     * 没有依赖，所以那一层才是并行的。
     */
    public List<ReviewDimensionResult> run(ReviewContext context) {
        List<ReviewDimensionResult> results = new ArrayList<>();
        for (ReviewPhase phase : phases) {
            if (phase.empty()) {
                // 空阶段（比如语义维度一个都没注册）不是错误，只是这一段不存在。
                // 调用方不需要为此特判，这也是允许 agents 为空的原因。
                continue;
            }
            if (!phase.gate().allows(results)) {
                String decided = decided(results);
                log.info("阶段「{}」未执行：已有决定性结论（{}）", phase.name(), decided);
                // 拦下也必须产出结果行，且必须写明原因 —— 直接跳过这一段的话，
                // 下游只会看到「未返回结果」，那是另一件事。
                results.addAll(skipped(phase, decided));
                continue;
            }
            results.addAll(runPhase(phase, context));
        }
        return results;
    }

    /**
     * 这一批并行跑，整体受阶段预算约束。
     *
     * 用 {@code invokeAll} 而不是逐个 {@code get(timeout)}：后者的超时是按 agent 各算一遍的，
     * 串起来最坏是 N×timeout，而这里要的是**这一批的整体上限**。
     * invokeAll 到点会取消未完成的任务，返回值里那几个 future 呈 cancelled 状态，
     * 取消会中断正在等模型的线程（{@code HttpClient} 的调用是可中断的），连接随之关掉。
     *
     * <b>取消有一个信息上的代价，得说清楚</b>：被取消的任务自己的返回值拿不到了
     * （{@code future.get()} 只会抛 CancellationException），所以落库那行记的是
     * 「超时未返回」，而不是它内部真正的失败原因（比如上游 500）。
     * 真正的原因在 {@code LlmClient} 每一次尝试的 WARN 日志里 —— 排障时看日志，别只看库。
     */
    private List<ReviewDimensionResult> runPhase(ReviewPhase phase, ReviewContext context) {
        List<DimensionReviewer> agents = phase.agents();
        List<Callable<ReviewDimensionResult>> tasks = new ArrayList<>(agents.size());
        for (DimensionReviewer agent : agents) {
            tasks.add(() -> safeReview(agent, context));
        }

        List<Future<ReviewDimensionResult>> futures;
        try {
            futures = executor.invokeAll(tasks, phase.budgetMs(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            // 中断是「我们被要求停下」，不是「维度跑挂了」，但对外都得是 ERROR ——
            // 返回空列表的话调用方只能补 ERROR，不如在这里就说清原因。
            return failedAll(agents, "审方被中断");
        } catch (RejectedExecutionException ex) {
            // 线程池已关闭（应用正在停机）。绝不能返回空结果：空结果汇总后是「没有任何风险发现」。
            log.error("审方线程池不可用，阶段「{}」全部维度标记为失败", phase.name(), ex);
            return failedAll(agents, "审方线程池不可用: " + ex.getMessage());
        }

        List<ReviewDimensionResult> results = new ArrayList<>(agents.size());
        for (int i = 0; i < agents.size(); i++) {
            results.add(collect(agents.get(i).dimension(), futures.get(i), phase.budgetMs()));
        }
        return results;
    }

    private ReviewDimensionResult collect(ReviewDimension dimension,
                                          Future<ReviewDimensionResult> future,
                                          long budgetMs) {
        if (future.isCancelled()) {
            return ReviewDimensionResult.failed(dimension, budgetMs,
                    "维度超时未返回（上限 " + budgetMs + "ms）");
        }
        try {
            return future.get();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return ReviewDimensionResult.failed(dimension, 0, "审方被中断");
        } catch (ExecutionException ex) {
            Throwable cause = ex.getCause() == null ? ex : ex.getCause();
            log.error("审方维度执行异常 dimension={}", dimension, cause);
            return ReviewDimensionResult.failed(dimension, 0,
                    cause.getClass().getSimpleName() + ": " + cause.getMessage());
        }
    }

    /**
     * agent 实现约定不抛异常，这里是第二道防线。
     *
     * 需要它的原因很具体：并行任务抛出的异常会被包进 {@link ExecutionException}，
     * 而这条路径很容易被写成「catch 住然后 continue」—— 那样失败的维度会从结果里消失，
     * 汇总时补的 ERROR 虽然还在，但错误原因就丢成了一句笼统的话。
     * 在这里转成带原因的 ERROR，比让异常穿到外层更有信息量。
     */
    private ReviewDimensionResult safeReview(DimensionReviewer agent, ReviewContext context) {
        try {
            return agent.review(context);
        } catch (RuntimeException ex) {
            log.error("审方维度执行异常 dimension={}", agent.dimension(), ex);
            return ReviewDimensionResult.failed(agent.dimension(), 0,
                    ex.getClass().getSimpleName() + ": " + ex.getMessage());
        }
    }

    private static List<ReviewDimensionResult> skipped(ReviewPhase phase, String decided) {
        return phase.agents().stream()
                .map(agent -> ReviewDimensionResult.skipped(agent.dimension(), 0, phase.skipReason(decided)))
                .toList();
    }

    private static List<ReviewDimensionResult> failedAll(List<DimensionReviewer> agents, String reason) {
        return agents.stream()
                .map(agent -> ReviewDimensionResult.failed(agent.dimension(), 0, reason))
                .toList();
    }

    /**
     * 单个维度的结论是否**已经定下了最终处置**。
     *
     * 判据与 {@link ReviewAggregator} 一致：有 ERROR 时转人工、有 BLOCK 时驳回，
     * 两者都不是放行，且任何后续结论都改不成放行（WARN 顶多把风险抬到 MEDIUM）。
     * 这是 {@link ReviewPhase.PhaseGate#UNLESS_ALREADY_DECIDED} 的全部依据。
     */
    static boolean decisive(ReviewDimensionResult result) {
        return result.verdict() == ReviewVerdict.BLOCK || result.verdict() == ReviewVerdict.ERROR;
    }

    /** 形如 {@code INTERACTION=BLOCK DOSAGE=ERROR}，排序固定，便于测试与排障。 */
    private static String decided(List<ReviewDimensionResult> results) {
        return results.stream()
                .filter(ReviewSupervisor::decisive)
                .map(r -> r.dimension() + "=" + r.verdict())
                .sorted()
                .collect(Collectors.joining(" "));
    }
}
