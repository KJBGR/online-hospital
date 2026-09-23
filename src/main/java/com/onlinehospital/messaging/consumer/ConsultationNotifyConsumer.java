package com.onlinehospital.messaging.consumer;

import com.onlinehospital.messaging.ConsumeDedup;
import com.onlinehospital.messaging.DomainMessageHeaders;
import com.onlinehospital.messaging.KafkaTopics;
import com.onlinehospital.messaging.NotificationPolicy;
import com.onlinehospital.messaging.payload.ConsultationNotificationEvent;
import com.onlinehospital.repository.NotificationRepository;
import com.onlinehospital.service.notification.NotificationService;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

import java.util.Optional;

/**
 * 问诊事件 → 站内通知。
 *
 * 收件人由 {@link NotificationPolicy} 决定 —— 与生产端「哪些事件要投」用的是同一张表。
 * 这里只负责三件事：去重、调用路由、落库。**不在这里写任何 if-else 判断谁是收件人**：
 * 那种判断一旦在消费者里另写一份，就和生产端的过滤条件成了两份会各自漂移的真相。
 */
@Component
public class ConsultationNotifyConsumer {

    private static final Logger log = LoggerFactory.getLogger(ConsultationNotifyConsumer.class);

    private final ConsumeDedup dedup;
    private final NotificationService notificationService;
    private final NotificationRepository notificationRepository;

    public ConsultationNotifyConsumer(ConsumeDedup dedup,
                                      NotificationService notificationService,
                                      NotificationRepository notificationRepository) {
        this.dedup = dedup;
        this.notificationService = notificationService;
        this.notificationRepository = notificationRepository;
    }

    @KafkaListener(topics = KafkaTopics.CONSULTATION_NOTIFY, containerFactory = "notifyListenerFactory")
    public void onConsultationEvent(ConsumerRecord<String, ConsultationNotificationEvent> record) {
        ConsultationNotificationEvent event = record.value();
        if (event == null || event.eventId() == null || event.consultationId() == null) {
            throw new IllegalStateException("问诊通知事件缺少 eventId 或 consultationId, key=" + record.key());
        }

        String messageId = DomainMessageHeaders.string(record.headers(), DomainMessageHeaders.MESSAGE_ID);
        if (!dedup.acquire(KafkaTopics.CONSULTATION_NOTIFY, KafkaTopics.GROUP_NOTIFY, messageId)) {
            return;
        }

        try {
            Optional<NotificationPolicy.Recipe> recipe = NotificationPolicy.route(event);
            if (recipe.isEmpty()) {
                // 投出来了但不需要通知：MESSAGE_SENT/CREATED，或者收款人还不可知。
                // 这是合法结论 —— 仍然算处理成功，否则每条这样的消息都要走满重试再进死信。
                log.debug("该事件不产生通知 consultationId={} 事件={}",
                        event.consultationId(), event.eventType());
                dedup.markConsumed(KafkaTopics.CONSULTATION_NOTIFY, KafkaTopics.GROUP_NOTIFY, messageId);
                return;
            }

            NotificationPolicy.Recipe target = recipe.get();

            // 便宜的预检查：避免重复消息走到 INSERT 那一步再靠唯一键失败。
            // 它**不是**判定 —— 权威是下面的唯一键，这里只是省一次异常。
            if (notificationRepository.findByRecipientIdAndSourceTypeAndSourceId(
                    target.recipientId(), NotificationPolicy.SOURCE_CONSULTATION_EVENT, target.sourceId())
                    .isPresent()) {
                log.debug("通知已存在，跳过 recipientId={} sourceId={}", target.recipientId(), target.sourceId());
                dedup.markConsumed(KafkaTopics.CONSULTATION_NOTIFY, KafkaTopics.GROUP_NOTIFY, messageId);
                return;
            }

            notificationService.create(target);
            // markConsumed 排在业务成功之后 —— 顺序反过来（先记已处理再做事）一旦做事失败，
            // 重投会被自己刚记下的那条挡掉，消息静默丢失。见 ConsumeDedup 的类注释。
            dedup.markConsumed(KafkaTopics.CONSULTATION_NOTIFY, KafkaTopics.GROUP_NOTIFY, messageId);
        } catch (RuntimeException ex) {
            dedup.release(KafkaTopics.CONSULTATION_NOTIFY, KafkaTopics.GROUP_NOTIFY, messageId);
            throw ex;
        }
    }
}
