package com.onlinehospital.domain.enums;

/**
 * 死信的生命周期。
 *
 * 有 PENDING 之外的状态，是为了让这张表**可收敛**：一个只增不减的死信表，
 * 半年后会变成没人敢删、也没人看得懂的历史包袱。
 */
public enum DeadLetterStatus {
    /** 还没人处理 */
    PENDING,
    /** 已经人工/任务重投出去 */
    REPLAYED,
    /** 确认丢弃（业务上已经不需要了，比如处方早就被别的路径审过了） */
    DISCARDED
}
