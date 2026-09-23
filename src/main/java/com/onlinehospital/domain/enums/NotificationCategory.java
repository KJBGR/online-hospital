package com.onlinehospital.domain.enums;

/**
 * 通知的分类，用来决定客户端把它放在哪个 tab 下。
 *
 * 只用两个值：问诊相关的、处方相关的。不再往下细分（「审核通知」「用药提醒」……）——
 * 分类是给收件人做筛选用的，值多了筛选器本身就没人用，而每个值都要在路由表里维护。
 */
public enum NotificationCategory {
    CONSULTATION,
    PRESCRIPTION
}
