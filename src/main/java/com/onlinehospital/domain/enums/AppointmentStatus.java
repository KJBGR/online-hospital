package com.onlinehospital.domain.enums;

import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

/**
 * 挂号单状态。
 *
 * PENDING_PAYMENT 的存在是「号源回收」这条链的前提：占住号但不付款的单子
 * 必须能超时释放，否则号源会被僵尸单锁死。
 */
public enum AppointmentStatus {
    PENDING_PAYMENT,
    BOOKED,
    CONSULTING,
    COMPLETED,
    CANCELLED,
    EXPIRED;

    private static final Map<AppointmentStatus, Set<AppointmentStatus>> ALLOWED = Map.of(
            PENDING_PAYMENT, EnumSet.of(BOOKED, CANCELLED, EXPIRED),
            BOOKED, EnumSet.of(CONSULTING, CANCELLED, EXPIRED),
            CONSULTING, EnumSet.of(COMPLETED, CANCELLED),
            COMPLETED, EnumSet.noneOf(AppointmentStatus.class),
            CANCELLED, EnumSet.noneOf(AppointmentStatus.class),
            EXPIRED, EnumSet.noneOf(AppointmentStatus.class)
    );

    public boolean canTransitionTo(AppointmentStatus next) {
        return ALLOWED.getOrDefault(this, Set.of()).contains(next);
    }

    /** 终态：不会再迁移，不会再被回收任务扫到 */
    public boolean isTerminal() {
        return this == COMPLETED || this == CANCELLED || this == EXPIRED;
    }

    /** 是否仍占着号源 —— 回收与统计口径都以它为准 */
    public boolean holdsSlot() {
        return this == PENDING_PAYMENT || this == BOOKED || this == CONSULTING;
    }
}
