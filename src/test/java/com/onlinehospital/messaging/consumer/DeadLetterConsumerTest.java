package com.onlinehospital.messaging.consumer;

import com.onlinehospital.domain.entity.DeadLetter;
import com.onlinehospital.domain.enums.DeadLetterStatus;
import com.onlinehospital.messaging.DomainMessageHeaders;
import com.onlinehospital.messaging.KafkaTopics;
import com.onlinehospital.repository.DeadLetterRepository;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.kafka.support.KafkaHeaders;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/**
 * 死信归档。
 *
 * 这张表的唯一用途是「事后有人来看」，所以断言的重点全在**那一行能不能把事情说清楚**：
 * 原 topic、原 key、原始 payload、异常类、尝试次数。少任何一栏，
 * 半年后翻到这条记录的人都得回去猜。
 *
 * 特别钉 attempts：它的值是二进制头，读法写错只会安静地得到 null，
 * 而那一栏在表里看起来只是「没填」。
 */
class DeadLetterConsumerTest {

    private static final String MESSAGE_ID = "msg-dead-1";

    private DeadLetterRepository deadLetterRepository;
    private DeadLetterConsumer consumer;

    @BeforeEach
    void setUp() {
        deadLetterRepository = mock(DeadLetterRepository.class);
        consumer = new DeadLetterConsumer(deadLetterRepository);
    }

    @Test
    @DisplayName("归档完整：原 topic、消费组、key、payload、异常、次数都落下来")
    void archivesEverythingNeededToDebug() {
        ConsumerRecord<String, Map<String, Object>> record = new ConsumerRecord<>(
                KafkaTopics.PRESCRIPTION_REVIEW_DLT, 2, 17L, "88", Map.of("prescriptionId", 88, "reason", "一维异常"));
        record.headers().add(DomainMessageHeaders.MESSAGE_ID, DomainMessageHeaders.bytes(MESSAGE_ID));
        record.headers().add(KafkaHeaders.DLT_EXCEPTION_FQCN, utf8("com.onlinehospital.common.BizException"));
        record.headers().add(KafkaHeaders.DLT_EXCEPTION_MESSAGE, utf8("处方不存在"));
        record.headers().add(KafkaHeaders.DELIVERY_ATTEMPT, ByteBuffer.allocate(Integer.BYTES).putInt(5).array());

        consumer.onDeadLetter(record);

        DeadLetter saved = capture();
        assertThat(saved.getTopic()).as("记的是原 topic，不是 DLT —— 排障的人要按原来的 topic 找")
                .isEqualTo(KafkaTopics.PRESCRIPTION_REVIEW);
        assertThat(saved.getConsumerGroup()).isEqualTo(KafkaTopics.GROUP_REVIEW);
        assertThat(saved.getMessageKey()).isEqualTo("88");
        assertThat(saved.getMessageId()).isEqualTo(MESSAGE_ID);
        assertThat(saved.getPayload()).containsEntry("prescriptionId", 88);
        assertThat(saved.getErrorClass()).isEqualTo("com.onlinehospital.common.BizException");
        assertThat(saved.getErrorMessage()).isEqualTo("处方不存在");
        assertThat(saved.getAttempts()).isEqualTo(5);
        assertThat(saved.getStatus()).isEqualTo(DeadLetterStatus.PENDING);
    }

    @Test
    @DisplayName("通知 topic 的死信也认得出来 —— 两个 DLT 共用一个归档器，映射不能只认一个")
    void mapsTheNotifyDeadLetterToo() {
        ConsumerRecord<String, Map<String, Object>> record = new ConsumerRecord<>(
                KafkaTopics.CONSULTATION_NOTIFY_DLT, 0, 3L, "42", Map.of("eventId", 700L));

        consumer.onDeadLetter(record);

        DeadLetter saved = capture();
        assertThat(saved.getTopic()).isEqualTo(KafkaTopics.CONSULTATION_NOTIFY);
        assertThat(saved.getConsumerGroup()).isEqualTo(KafkaTopics.GROUP_NOTIFY);
    }

    @Test
    @DisplayName("没有投递次数头 → 记 1（一次都没重试过就死了），不记 0")
    void attemptsDefaultsToOne() {
        consumer.onDeadLetter(minimal());

        assertThat(capture().getAttempts())
                .as("0 次投递在语义上不可能：那条消息并不存在")
                .isEqualTo(1);
    }

    @Test
    @DisplayName("同时有包装类与 cause 时记 cause —— 包装类的名字每条记录都一样，记它等于没有信息")
    void prefersTheCauseOverTheFrameworkWrapper() {
        ConsumerRecord<String, Map<String, Object>> record = minimal();
        record.headers().add(KafkaHeaders.DLT_EXCEPTION_FQCN, utf8("org.springframework.kafka.listener.ListenerExecutionFailedException"));
        record.headers().add(KafkaHeaders.DLT_EXCEPTION_CAUSE_FQCN, utf8("com.onlinehospital.common.BizException"));

        consumer.onDeadLetter(record);

        assertThat(capture().getErrorClass())
                .as("真 broker 上的实测形态：fqcn 是 Spring 的包装类，cause-fqcn 才是业务异常")
                .isEqualTo("com.onlinehospital.common.BizException");
    }

    @Test
    @DisplayName("异常头缺失 → error_class 记 UNKNOWN，不记空串")
    void missingExceptionHeadersFallBackToAProductName() {
        consumer.onDeadLetter(minimal());

        DeadLetter saved = capture();
        assertThat(saved.getErrorClass()).isEqualTo("UNKNOWN");
        assertThat(saved.getErrorMessage()).isNull();
    }

    @Test
    @DisplayName("异常信息超长被截断：为了存下它反而插不进去，是最没道理的一种失败")
    void overlongErrorMessageIsTruncated() {
        String long_ = "x".repeat(2000);
        ConsumerRecord<String, Map<String, Object>> record = minimal();
        record.headers().add(KafkaHeaders.DLT_EXCEPTION_MESSAGE, utf8(long_));

        consumer.onDeadLetter(record);

        DeadLetter saved = capture();
        assertThat(saved.getErrorMessage()).hasSize(1024);
        assertThat(saved.getErrorMessage()).endsWith("...");
    }

    /** 只有必需那些头的一条死信：两个可选头（异常、投递次数）都缺。 */
    private ConsumerRecord<String, Map<String, Object>> minimal() {
        return new ConsumerRecord<>(KafkaTopics.PRESCRIPTION_REVIEW_DLT, 0, 1L, "88", Map.of("prescriptionId", 88));
    }

    private DeadLetter capture() {
        ArgumentCaptor<DeadLetter> captor = ArgumentCaptor.forClass(DeadLetter.class);
        verify(deadLetterRepository).save(captor.capture());
        return captor.getValue();
    }

    private byte[] utf8(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }
}
