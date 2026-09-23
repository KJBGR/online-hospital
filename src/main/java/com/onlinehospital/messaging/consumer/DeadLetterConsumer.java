package com.onlinehospital.messaging.consumer;

import com.onlinehospital.domain.entity.DeadLetter;
import com.onlinehospital.messaging.DomainMessageHeaders;
import com.onlinehospital.messaging.KafkaTopics;
import com.onlinehospital.repository.DeadLetterRepository;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.header.Headers;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.support.KafkaHeaders;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.Map;

/**
 * 死信归档：把重试耗尽的 DLT 消息落进 {@code dead_letter} 表。
 *
 * <b>为什么必须有这一步，而不是「发到 DLT topic 就算处理了」。</b>
 * 一个没人读的 DLT 等于一个更隐蔽的丢弃点 —— 消息确实没丢，但也没有任何人会知道
 * 它在那儿，直到有人想起来去翻 Kafka。落库之后它出现在一个能被 SQL 查、
 * 能被接口列出来的地方，这才是「死信」这个词该有的样子。
 *
 * 读 DLT 的消费者就是「有人读」这件事的实现。它自己不设死信：归档失败没有下一层，
 * 所以它的容器工厂配的是「重试 3 次后放弃并记 ERROR」——无路可退时的正确行为是大声失败。
 *
 * payload 反序列化成 {@code Map} 而不是具体业务类型：归档器不该认识业务类型，
 * 否则每加一个 topic 都要改它，而它偏偏是那个必须一直能工作的组件。
 */
@Component
public class DeadLetterConsumer {

    private static final Logger log = LoggerFactory.getLogger(DeadLetterConsumer.class);

    /** 异常头缺失时的占位。error_class 是 NOT NULL，空字符串会让「没记到」和「异常类名是空」分不清。 */
    private static final String UNKNOWN = "UNKNOWN";

    private final DeadLetterRepository deadLetterRepository;

    public DeadLetterConsumer(DeadLetterRepository deadLetterRepository) {
        this.deadLetterRepository = deadLetterRepository;
    }

    @KafkaListener(
            topics = {KafkaTopics.PRESCRIPTION_REVIEW_DLT, KafkaTopics.CONSULTATION_NOTIFY_DLT},
            containerFactory = "deadLetterListenerFactory")
    @Transactional
    public void onDeadLetter(ConsumerRecord<String, Map<String, Object>> record) {
        String originalTopic = KafkaTopics.originalTopicOf(record.topic());
        Headers headers = record.headers();

        DeadLetter dead = new DeadLetter();
        dead.setTopic(originalTopic);
        dead.setConsumerGroup(KafkaTopics.consumerGroupOf(originalTopic));
        dead.setMessageKey(record.key());
        dead.setMessageId(DomainMessageHeaders.string(headers, DomainMessageHeaders.MESSAGE_ID));
        dead.setPayload(record.value());
        dead.setErrorClass(errorClassOf(headers));
        // 这个头是「最外层异常的消息 + "; " + cause 的消息」。带着包装类那一段方法签名，
        // 所以它比理想的长，但真实原因确实在里面（实测：…threw exception; 处方不存在）。
        // 没有去拆那个 "; " —— 拼接格式是 Spring 的内部实现细节，拆它就等于把归档器
        // 绑在一个不承诺的格式上；而多几十个字符的代价远小于拆错一次丢掉真因。
        dead.setErrorMessage(truncate(headerText(headers, KafkaHeaders.DLT_EXCEPTION_MESSAGE, null), 1024));
        // 读不到就记 1（= 一次都没重试过就死了）。不记 0：0 次投递等于这条消息不存在，
        // 而它明明存在。宁可低估重试次数，也不要写一个语义上不可能的值。
        Integer attempt = DomainMessageHeaders.deliveryAttempt(headers);
        dead.setAttempts(attempt == null || attempt < 1 ? 1 : attempt);

        deadLetterRepository.save(dead);

        // WARN 而不是 ERROR：进死信是**设计好的终态**，不是系统故障。
        // 用 ERROR 会让日志里真正的故障淹没在每次重试耗尽的噪音里。
        log.warn("死信已归档 topic={} key={} messageId={} 异常={} 尝试={}",
                originalTopic, record.key(), dead.getMessageId(),
                dead.getErrorClass(), dead.getAttempts());
    }

    /**
     * 归档用的异常类名，**优先取 cause 而不是最外层那个**。
     *
     * 监听器里抛出的异常会被容器包成 {@code ListenerExecutionFailedException} 再交给错误处理器，
     * 于是最外层的类型是个常量 —— 每一条归档记录都会写着同一个类名，那一列看着有数据，
     * 实际一点信息量都没有。真实类型只有 {@code kafka_dlt-exception-cause-fqcn} 里有。
     *
     * 实测（2026-09-23，真 broker）：一条业务上不存在的处方打出来的头是
     * {@code fqcn=ListenerExecutionFailedException} 配 {@code cause-fqcn=BizException}。
     *
     * 没有 cause 头时退回最外层 —— 那种情况说明异常本来就没被包装，最外层就是真的。
     */
    private String errorClassOf(Headers headers) {
        String cause = headerText(headers, KafkaHeaders.DLT_EXCEPTION_CAUSE_FQCN, null);
        return cause != null ? cause : headerText(headers, KafkaHeaders.DLT_EXCEPTION_FQCN, UNKNOWN);
    }

    private String headerText(Headers headers, String name, String fallback) {
        String value = DomainMessageHeaders.string(headers, name);
        return value == null || value.isBlank() ? fallback : value;
    }

    /**
     * 超长截断。不截断的话插入会以「Data too long」失败 ——
     * 而那是我们唯一一份失败原因的记录，为了存下它反而把它弄丢了。
     */
    private String truncate(String value, int max) {
        if (value == null || value.length() <= max) {
            return value;
        }
        return value.substring(0, max - 3) + "...";
    }
}
