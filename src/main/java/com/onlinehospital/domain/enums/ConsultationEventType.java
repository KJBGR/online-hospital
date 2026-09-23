package com.onlinehospital.domain.enums;

/**
 * 事件类型。consultation_event 是 append-only 的，status 只是它的一次投影 ——
 * 所以每发生一次状态迁移，必须有一条对应事件，不允许只改 status。
 */
public enum ConsultationEventType {
    CREATED,
    ASSIGNED,
    DOCTOR_JOINED,
    MESSAGE_SENT,
    PRESCRIPTION_ISSUED,
    REVIEW_DONE,
    FINISHED,
    CANCELLED
}
