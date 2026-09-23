package com.onlinehospital.service.slot;

/**
 * 单张挂号单回收的结局。
 *
 * 单独成文件而不是嵌在服务里：它被事务单元（{@link AppointmentExpiryService}）
 * 与批量编排（{@link AppointmentRecycleService}）两边引用，
 * 嵌在任意一边都会让另一边依赖一个不相关的类。
 */
public enum RecycleOutcome {

    /** 本次抢到了所有权，号源已归还 */
    RECYCLED,

    /**
     * 状态已不是待支付 —— 付过款、已取消，或被另一条回收路径抢先。
     * 这不是错误，是回收任务最常见的正常结局：延迟队列与分片扫描本就会扫到同一张单。
     */
    SKIPPED,

    /** 单子不存在。正常路径产不出这个结果，出现即数据问题 */
    NOT_FOUND
}
