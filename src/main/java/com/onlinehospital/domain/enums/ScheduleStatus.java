package com.onlinehospital.domain.enums;

public enum ScheduleStatus {
    OPEN,
    CLOSED,
    FULL;

    /** 这个号源池此刻能不能被预约 */
    public boolean acceptable() {
        return this == OPEN;
    }
}
