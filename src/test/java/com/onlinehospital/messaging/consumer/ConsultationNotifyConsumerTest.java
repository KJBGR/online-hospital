package com.onlinehospital.messaging.consumer;

import com.onlinehospital.domain.entity.Notification;
import com.onlinehospital.domain.enums.ConsultationEventType;
import com.onlinehospital.messaging.ConsumeDedup;
import com.onlinehospital.messaging.DomainMessageHeaders;
import com.onlinehospital.messaging.KafkaTopics;
import com.onlinehospital.messaging.NotificationPolicy;
import com.onlinehospital.messaging.payload.ConsultationNotificationEvent;
import com.onlinehospital.repository.NotificationRepository;
import com.onlinehospital.service.notification.NotificationService;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 通知消费者的四条路径。
 *
 * 共同的性质是：**只有「真的插了一条通知」才算干了活，其余三种（不需要通知、
 * 已经通知过、去重挡住）都必须记成「处理成功」**。漏掉任何一种，那条消息都会
 * 走满重试再进死信 —— 而死信表里躺着的会是「本来就不需要做任何事」的记录，
 * 真正需要人看的那些被淹在里面。
 */
class ConsultationNotifyConsumerTest {

    private static final String TOPIC = KafkaTopics.CONSULTATION_NOTIFY;
    private static final String GROUP = KafkaTopics.GROUP_NOTIFY;
    private static final String MESSAGE_ID = "msg-42";
    private static final Long EVENT_ID = 700L;
    private static final Long CONSULTATION_ID = 42L;
    private static final Long PATIENT_ID = 1001L;
    private static final Long DOCTOR_ID = 2002L;

    private ConsumeDedup dedup;
    private NotificationService notificationService;
    private NotificationRepository notificationRepository;
    private ConsultationNotifyConsumer consumer;

    @BeforeEach
    void setUp() {
        dedup = mock(ConsumeDedup.class);
        notificationService = mock(NotificationService.class);
        notificationRepository = mock(NotificationRepository.class);
        consumer = new ConsultationNotifyConsumer(dedup, notificationService, notificationRepository);
        when(dedup.acquire(eq(TOPIC), eq(GROUP), anyString())).thenReturn(true);
        // 预检查的默认答案：库里没有同源通知。返回 null 会直接 NPE，
        // 而那不是被测代码的问题 —— mock 的默认返回值在 Optional 这类类型上不可用。
        when(notificationRepository.findByRecipientIdAndSourceTypeAndSourceId(any(), any(), any()))
                .thenReturn(Optional.empty());
    }

    @Test
    @DisplayName("正常路径：路由出收件人 → 落库 → 落第二层")
    void createsTheNotification() {
        consumer.onConsultationEvent(record(ConsultationEventType.DOCTOR_JOINED, Map.of(), DOCTOR_ID));

        ArgumentCaptor<NotificationPolicy.Recipe> captor =
                ArgumentCaptor.forClass(NotificationPolicy.Recipe.class);
        verify(notificationService).create(captor.capture());
        assertThat(captor.getValue().recipientId()).isEqualTo(PATIENT_ID);
        assertThat(captor.getValue().sourceId()).as("幂等键取事件 id").isEqualTo(EVENT_ID);
        verify(dedup).markConsumed(TOPIC, GROUP, MESSAGE_ID);
    }

    @Test
    @DisplayName("决定不通知的事件（MESSAGE_SENT）→ 记成功，不落库")
    void silentlySkippedEventsAreStillSuccess() {
        consumer.onConsultationEvent(record(ConsultationEventType.MESSAGE_SENT, Map.of("text", "您好"), DOCTOR_ID));

        verify(notificationService, never()).create(any());
        verify(dedup).markConsumed(TOPIC, GROUP, MESSAGE_ID);
    }

    @Test
    @DisplayName("预检查发现同源通知已存在 → 记成功，不再 insert")
    void preExistingNotificationShortCircuits() {
        when(notificationRepository.findByRecipientIdAndSourceTypeAndSourceId(
                PATIENT_ID, NotificationPolicy.SOURCE_CONSULTATION_EVENT, EVENT_ID))
                .thenReturn(Optional.of(new Notification()));

        consumer.onConsultationEvent(record(ConsultationEventType.DOCTOR_JOINED, Map.of(), DOCTOR_ID));

        verify(notificationService, never()).create(any());
        verify(dedup).markConsumed(TOPIC, GROUP, MESSAGE_ID);
    }

    @Test
    @DisplayName("落库抛异常 → 释放第一层并抛出，否则重试会被自己挡住")
    void failureReleasesTheKey() {
        when(notificationService.create(any())).thenThrow(new RuntimeException("db down"));

        assertThatThrownBy(() -> consumer.onConsultationEvent(
                record(ConsultationEventType.DOCTOR_JOINED, Map.of(), DOCTOR_ID)))
                .isInstanceOf(RuntimeException.class);

        verify(dedup).release(TOPIC, GROUP, MESSAGE_ID);
        verify(dedup, never()).markConsumed(any(), any(), any());
    }

    @Test
    @DisplayName("重复消息被去重挡住 → 一次都不碰库")
    void duplicatesNeverTouchTheRepository() {
        when(dedup.acquire(eq(TOPIC), eq(GROUP), anyString())).thenReturn(false);

        consumer.onConsultationEvent(record(ConsultationEventType.DOCTOR_JOINED, Map.of(), DOCTOR_ID));

        verify(notificationService, never()).create(any());
        verify(notificationRepository, never())
                .findByRecipientIdAndSourceTypeAndSourceId(any(), any(), any());
    }

    @Test
    @DisplayName("事件缺 eventId → 抛出去送死信，不安静地 ack（缺幂等键的通知无法去重）")
    void malformedEventGoesToTheDeadLetter() {
        ConsultationNotificationEvent broken = new ConsultationNotificationEvent(
                null, CONSULTATION_ID, PATIENT_ID, DOCTOR_ID,
                ConsultationEventType.DOCTOR_JOINED.name(), Map.of(), DOCTOR_ID);

        assertThatThrownBy(() -> consumer.onConsultationEvent(record(broken)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("eventId");

        verify(notificationService, never()).create(any());
    }

    private ConsumerRecord<String, ConsultationNotificationEvent> record(ConsultationEventType type,
                                                                        Map<String, Object> payload,
                                                                        Long actorId) {
        return record(new ConsultationNotificationEvent(EVENT_ID, CONSULTATION_ID, PATIENT_ID, DOCTOR_ID,
                type.name(), payload, actorId));
    }

    private ConsumerRecord<String, ConsultationNotificationEvent> record(ConsultationNotificationEvent value) {
        ConsumerRecord<String, ConsultationNotificationEvent> record =
                new ConsumerRecord<>(TOPIC, 0, 0L, String.valueOf(CONSULTATION_ID), value);
        record.headers().add(DomainMessageHeaders.MESSAGE_ID, DomainMessageHeaders.bytes(MESSAGE_ID));
        return record;
    }
}
