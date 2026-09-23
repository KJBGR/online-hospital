package com.onlinehospital.service.review;

import java.util.List;

/**
 * 一个审方阶段的声明：**谁跑、跑多久、什么条件下跑**。
 *
 * 做成数据而不是一段 if 链，理由是「第二阶段该不该跑」这条策略原来硬编码在
 * {@code PrescriptionReviewService} 里，而它的判据是「本地段有没有 BLOCK/ERROR」——
 * 一个只对「本地 + 语义」这种两段结构成立的假设。多一个阶段（比如将来接
 * 处方 OCR 之后按图像内容再审一遍，它的预算和闸门都不一样）就得回去改那段 if 链，
 * 而改动点在调度逻辑里，最容易被顺手改坏。
 *
 * 阶段之间**共享同一批已产出的结果**：后面的阶段能看到前面阶段的结论，
 * 闸门正是建立在这一点上的。
 *
 * @param name    给人看的阶段名（进日志与 SKIPPED 理由）
 * @param agents  这个阶段里的 worker。空列表的阶段会被整个跳过 ——
 *                允许为空是有意的：语义维度可以因为没注册而缺席，
 *                那时不需要调用方特判
 * @param budgetMs 这一批的**整体**上限，不是每个 agent 各一份
 * @param gate    什么条件下跑这一阶段
 * @param gateNote 被闸门拦下时补在理由后面的说明（可为空串）
 */
public record ReviewPhase(String name,
                          List<DimensionReviewer> agents,
                          long budgetMs,
                          PhaseGate gate,
                          String gateNote) {

    public ReviewPhase(String name, List<DimensionReviewer> agents, long budgetMs, PhaseGate gate) {
        this(name, agents, budgetMs, gate, "");
    }

    /**
     * 阶段闸门。**刻意是个封闭的枚举，不是 {@code Predicate}。**
     *
     * 用 Predicate 的话，「这个阶段为什么没跑」只能由 lambda 的作者在注释里解释，
     * 而这条理由要进数据库的 detail 字段 —— 半年后看一行 SKIPPED，没人能从
     * 一个 lambda 复现出当时的判据。枚举取值是有限的、可穷举的，将来加第三个
     * 闸门时 switch 会编译报错，逼着人回来把理由写清楚。
     */
    public enum PhaseGate {

        /** 无条件跑。 */
        ALWAYS,

        /**
         * 已有 BLOCK 或 ERROR 时跳过。
         *
         * <b>这条闸门只保证一件事：跳过不会让结论变得更宽松。</b>
         * 已有 ERROR 时结论是转人工、已有 BLOCK 时是驳回，两种都不是放行；
         * 而 SKIPPED 在汇总那层被完全忽略（{@link ReviewAggregator}），
         * 所以「跳过整段」等价于「这一段什么都没说」，绝不等价于「这一段通过了」。
         *
         * 反过来说，**它不保证结论不变**：本地只有 BLOCK 时若把模型也跑一遍，
         * 而模型那边恰好失败（ERROR），最终处置会从驳回变成转人工（ERROR 优先于 BLOCK）。
         * 也就是说跳过这一段的后果是「更果断」，不是「更宽松」—— 这个方向是安全的，
         * 因为驳回本来就要医生改方重提，比让药师再确认一遍更省事。
         */
        UNLESS_ALREADY_DECIDED;

        /** 已经拿到的结果是否允许这个阶段开跑。 */
        public boolean allows(List<ReviewDimensionResult> soFar) {
            return switch (this) {
                case ALWAYS -> true;
                case UNLESS_ALREADY_DECIDED -> soFar.stream().noneMatch(ReviewSupervisor::decisive);
            };
        }
    }

    /** 这个阶段整体不会跑（没声明 agent）。 */
    public boolean empty() {
        return agents.isEmpty();
    }

    /**
     * 被闸门拦下时写进 detail 的理由。
     *
     * 必须写明**是谁**给出了决定性结论：只写「前序阶段已定论」，排障时无法判断
     * 当时是相互作用维命中禁忌还是剂量维算出了超量。
     */
    String skipReason(String decided) {
        String reason = "阶段「" + name + "」未执行：已有决定性结论（" + decided + "）";
        return gateNote.isBlank() ? reason : reason + "，" + gateNote;
    }
}
