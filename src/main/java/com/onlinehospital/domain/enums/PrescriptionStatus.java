package com.onlinehospital.domain.enums;

import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

public enum PrescriptionStatus {
    DRAFT,
    PENDING_REVIEW,
    APPROVED,
    REJECTED,
    DISPENSED;

    private static final Map<PrescriptionStatus, Set<PrescriptionStatus>> ALLOWED = Map.of(
            DRAFT, EnumSet.of(PENDING_REVIEW, REJECTED),
            // 被拒的处方可以改完再送审，所以 REJECTED 不是终态
            PENDING_REVIEW, EnumSet.of(APPROVED, REJECTED),
            REJECTED, EnumSet.of(PENDING_REVIEW),
            APPROVED, EnumSet.of(DISPENSED),
            DISPENSED, EnumSet.noneOf(PrescriptionStatus.class)
    );

    public boolean canTransitionTo(PrescriptionStatus next) {
        return ALLOWED.getOrDefault(this, Set.of()).contains(next);
    }
}
