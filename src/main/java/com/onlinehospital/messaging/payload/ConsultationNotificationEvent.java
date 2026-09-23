package com.onlinehospital.messaging.payload;

import java.util.Map;

/**
 * 一次问诊事件，用于生成站内通知。
 *
 * 字段是 {@code consultation_event} 的投影，不是它的副本：这里只需要「谁、对谁、发生了什么」，
 * 不需要事件表里的 seq / 版本那些账本字段。消费侧读了 payload 里的 approved 之类的值
 * 来措辞，所以 {@code eventPayload} 一并带过来。
 *
 * {@code eventId} 是**幂等键**，不是装饰：{@code notification} 表的唯一键
 * (recipient_id, source_type, source_id) 落的就是它。换成 consultationId 会在
 * 「同一个问诊里两张处方先后过审」时把第二条通知静默吞掉。
 *
 * **不含 MESSAGE_SENT。** 消息事件压根不会被投出来 —— 见
 * {@link com.onlinehospital.messaging.NotificationPolicy}：聊天里每说一句话就推一条站内通知
 * 是噪音，而消息本身就在问诊对话里，收件人打开就看到。
 */
public record ConsultationNotificationEvent(Long eventId,
                                            Long consultationId,
                                            Long patientId,
                                            Long doctorId,
                                            String eventType,
                                            Map<String, Object> eventPayload,
                                            Long actorId) {
}
