package com.onlinehospital.domain.enums;

/**
 * 审方维度。每个维度独立落一行结果（唯一键 uk_review_prescription_dim）。
 *
 * <b>分两类，因为它们的成败代价不一样。</b>本地三个维度是规则与图查询，毫秒级、无外部依赖，
 * 少一个都能在启动时发现；{@link #SEMANTIC} 依赖外部模型，秒级、会挂、也可能被配置关掉。
 * 把它们的「必需性」写进枚举，是为了让汇总那一层能区分
 * 「这个维度本该跑却没出结果」（必需维度必须补 ERROR，否则会静默退化成少跑一维）
 * 与「这个维度按设计没跑」（补 ERROR 会让整张处方无谓地转人工）。
 *
 * <b>顺序有意义</b>：{@code ordinal} 决定 review_summary 里各维度的排列顺序，
 * 而那是并行返回的，不按 enum 序排的话每次落库的摘要都不一样。新维度一律追加在末尾。
 */
public enum ReviewDimension {
    /** 药物相互作用：查有向图 */
    INTERACTION(true),
    /** 剂量：按体重/年龄/日上限 */
    DOSAGE(true),
    /** 适应症与禁忌：处方诊断 vs 药品禁忌 */
    INDICATION(true),
    /** 语义审方：把处方交给模型做整体合理性判断（含本地三维覆盖不到的配伍与用法） */
    SEMANTIC(false);

    private final boolean required;

    ReviewDimension(boolean required) {
        this.required = required;
    }

    /** 缺了它的结果就必须补 ERROR。可选维度缺结果时补 SKIPPED，不再当作故障。 */
    public boolean required() {
        return required;
    }
}
