package com.onlinehospital.messaging;

import org.apache.kafka.clients.producer.ProducerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.UUID;

/**
 * 发消息的唯一入口。
 *
 * <b>这是个 dual-write，不是 exactly-once，这一点必须先说清楚。</b>
 * 业务写库与发消息是两件事：库提交了而消息没发出去（broker 抖一下、网络断一下），
 * 消息就是丢了，而且没有任何自动机制会补。真正的解法是 outbox 表
 * （业务写入时同事务落一条待发记录，再由独立进程投递），本次没做。
 *
 * 之所以现在这样也能接受，是两条 topic 各自的失败后果不同：
 *   - 通知丢了 —— 少一条站内提醒，业务本身没有任何影响，可以接受；
 *   - 审方重跑任务丢了 —— 处方会停在 PENDING_REVIEW，**但药师可以手动重审**
 *     （{@code POST /api/prescriptions/{id}/review}），所以它是一个有人工兜底的洞，
 *     不是一个静默的洞。publish 失败时按 ERROR 打日志并带上 messageId，
 *     就是为了让这个洞在日志里看得见。
 *
 * 一句判断：**在引入 outbox 之前，不要把这里的投递当成可靠投递来依赖。**
 */
@Service
public class EventPublisher {

    private static final Logger log = LoggerFactory.getLogger(EventPublisher.class);

    private final KafkaTemplate<String, Object> kafkaTemplate;

    public EventPublisher(KafkaTemplate<String, Object> kafkaTemplate) {
        this.kafkaTemplate = kafkaTemplate;
    }

    /**
     * 发一条消息。
     *
     * @param topic   见 {@link KafkaTopics}
     * @param key     业务 id（处方 id / 问诊 id）。**不能传 null**，null 会让分区随机，
     *                同一业务对象的消息就失去了顺序保证。
     * @param payload 直接就是业务对象，不套信封 —— 元数据走 header
     * @return 本次的 messageId。生产者在业务动作里生成一次、重投复用同一个值，
     *         这是三层去重能成立的前提（每次都是新 id 的话，三层全都无效）。
     */
    public String publish(String topic, String key, Object payload) {
        String messageId = UUID.randomUUID().toString();
        publish(topic, key, messageId, payload);
        return messageId;
    }

    /**
     * 只在当前事务提交之后才发。**业务写库与投递同时发生时，一律用这个而不是 {@link #publish}。**
     *
     * 在事务里直接发的话，发出去的消息可能对应一次最终回滚的写入 ——
     * 消费侧读不到那条业务数据、或者读到已经被改回去的状态，于是产出一条描述
     * 从未发生之事的通知，或者一张永远处理不了、只能进死信的审方任务。
     * 这类消息撤不回来，也没有「重试一下就好」的说法。
     *
     * 反过来的代价是「提交成功但投递失败」（见类注释里的 dual-write 说明）——
     * 两个方向都做不到原子，只能选一个坏得不那么隐蔽的：先提交再投递，
     * 最坏是少一条消息 + 一条 ERROR 日志，而不是一条描述幻觉的消息。
     *
     * 放在 EventPublisher 上而不是让每个调用方自己写 TransactionSynchronization：
     * 那段同步代码两处一模一样，而它恰好是最不该被复制的东西 ——
     * 复制出来的第二份少一个 isSynchronizationActive 判断，就会在事务外静默地什么都不发。
     */
    public void publishAfterCommit(String topic, String key, Object payload) {
        Runnable send = () -> publish(topic, key, payload);

        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    send.run();
                }
            });
            return;
        }

        // 没有事务：说明调用方在事务外（自调用绕过代理，或测试里直接 new）。
        // 此时业务写入已经在自动提交下落库，立即发是对的；但这件事本身要说出来，
        // 因为它意味着调用方以为的「原子性」并不存在。
        log.warn("无事务上下文，publishAfterCommit 改为立即投递 topic={} key={}", topic, key);
        send.run();
    }

    /** 需要复用既有 messageId 时用这个（比如人工重投一条死信）。 */
    public void publish(String topic, String key, String messageId, Object payload) {
        if (key == null || key.isBlank()) {
            throw new IllegalArgumentException("Kafka 消息必须有业务 key，否则分区随机、顺序不保: " + topic);
        }

        ProducerRecord<String, Object> record = new ProducerRecord<>(topic, null, key, payload);
        record.headers().add(DomainMessageHeaders.MESSAGE_ID, DomainMessageHeaders.bytes(messageId));
        record.headers().add(DomainMessageHeaders.OCCURRED_AT, DomainMessageHeaders.nowEpochMillis());

        kafkaTemplate.send(record).whenComplete((result, ex) -> {
            if (ex != null) {
                // ERROR 而不是 WARN：这条消息确实没进去，且没有任何东西会自动补。
                // 日志里必须有 messageId 与 key，才能人工定位并重建这条消息。
                log.error("消息投递失败（已丢失，需人工重建） topic={} key={} messageId={}",
                        topic, key, messageId, ex);
                return;
            }
            if (log.isDebugEnabled()) {
                var metadata = result.getRecordMetadata();
                log.debug("消息已投递 topic={} partition={} offset={} key={} messageId={}",
                        metadata.topic(), metadata.partition(), metadata.offset(), key, messageId);
            }
        });
    }
}
