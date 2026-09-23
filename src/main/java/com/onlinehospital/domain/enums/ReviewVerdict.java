package com.onlinehospital.domain.enums;

/**
 * 单维度结论。
 *
 * ERROR 必须与 PASS 分开：一个维度跑失败时，如果按 PASS 记，
 * 整张处方会以「全维度过」的姿态放行 —— 这是审方系统最不能出的一类错。
 *
 * SKIPPED 又必须与 ERROR 分开，理由是对称的：走模型的那个维度可能被配置关掉，
 * 或者因为本地维度已经给出决定性结论而没必要跑。这两种情况按 ERROR 记的话，
 * 汇总会把它读成「没审出来」，于是每一张处方都无谓地转人工 —— 模板挂了一个
 * 看起来像好事的状态，把人工复核队列彻底淹掉。
 *
 * 所以四态的分工是：**跑过且通过 / 跑过但有风险 / 跑过且阻断 / 没跑出结论（ERROR）/ 按设计没跑（SKIPPED）**。
 */
public enum ReviewVerdict {
    PASS,
    WARN,
    BLOCK,
    /** 该维度执行失败，既不代表通过也不代表不通过 */
    ERROR,
    /** 按设计未运行（配置关掉，或前序阶段已有决定性结论）。同样不代表通过。 */
    SKIPPED;

    /** 是否阻断处方 */
    public boolean blocks() {
        return this == BLOCK;
    }
}
