package com.onlinehospital.domain.enums;

/** 处方综合风险等级，由各维度结论汇总而来 */
public enum RiskLevel {
    NONE,
    LOW,
    MEDIUM,
    HIGH,
    BLOCK;

    public static RiskLevel worse(RiskLevel a, RiskLevel b) {
        return a.ordinal() >= b.ordinal() ? a : b;
    }
}
