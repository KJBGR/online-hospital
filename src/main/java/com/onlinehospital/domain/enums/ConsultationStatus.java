package com.onlinehospital.domain.enums;

import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

/**
 * 问诊状态机。
 *
 * 合法迁移写死在 ALLOWED 里，service 一律走 {@link #canTransitionTo}，
 * 不允许在各处写 if (status == X) 的散装判断 —— 那样加一个状态要改 N 个地方，
 * 且必然漏掉某个分支（漏掉的那个分支通常是「静默放行」）。
 */
public enum ConsultationStatus {
    /** 挂号成功，尚未分配医生 */
    CREATED,
    /** 已分配医生，等医生接诊 */
    WAITING,
    /** 医生已接诊，问答进行中 */
    IN_PROGRESS,
    /** 医生已开方，等药师审方 */
    PENDING_REVIEW,
    /** 审方通过，问诊结束 */
    FINISHED,
    CANCELLED;

    private static final Map<ConsultationStatus, Set<ConsultationStatus>> ALLOWED = Map.of(
            CREATED, EnumSet.of(WAITING, CANCELLED),
            WAITING, EnumSet.of(IN_PROGRESS, CANCELLED),
            // 审方不通过会打回 IN_PROGRESS 让医生改方
            IN_PROGRESS, EnumSet.of(PENDING_REVIEW, CANCELLED),
            PENDING_REVIEW, EnumSet.of(FINISHED, IN_PROGRESS, CANCELLED),
            FINISHED, EnumSet.noneOf(ConsultationStatus.class),
            CANCELLED, EnumSet.noneOf(ConsultationStatus.class)
    );

    public boolean canTransitionTo(ConsultationStatus next) {
        return ALLOWED.getOrDefault(this, Set.of()).contains(next);
    }

    public boolean isTerminal() {
        return this == FINISHED || this == CANCELLED;
    }

    /** 医生此刻能不能往里发消息 */
    public boolean acceptsMessages() {
        return this == IN_PROGRESS || this == PENDING_REVIEW;
    }
}
