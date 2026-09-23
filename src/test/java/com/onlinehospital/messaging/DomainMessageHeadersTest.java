package com.onlinehospital.messaging;

import org.apache.kafka.common.header.Headers;
import org.apache.kafka.common.header.internals.RecordHeaders;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.kafka.support.KafkaHeaders;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 消息头的读写。
 *
 * 值得单独测的是 {@link DomainMessageHeaders#deliveryAttempt}：Spring Kafka 把投递次数
 * 写成 4 字节二进制，而本仓库读头的通用方法走的是 UTF-8 文本。用错了不会报错 ——
 * {@code Long.parseLong} 拿到乱码只会安静地返回 null，于是死信表里的 attempts
 * 永远缺一栏，谁也不会发现。所以两种编码都要钉住。
 */
class DomainMessageHeadersTest {

    @Test
    @DisplayName("deliveryAttempt 解得出 Spring Kafka 写的 4 字节二进制")
    void readsTheBinaryDeliveryAttempt() {
        Headers headers = new RecordHeaders();
        headers.add(KafkaHeaders.DELIVERY_ATTEMPT, ByteBuffer.allocate(Integer.BYTES).putInt(3).array());

        assertThat(DomainMessageHeaders.deliveryAttempt(headers)).isEqualTo(3);
    }

    @Test
    @DisplayName("deliveryAttempt 也认文本形式 —— 换一个生产者不该让这一栏变成 null")
    void readsTheTextualDeliveryAttempt() {
        Headers headers = new RecordHeaders();
        headers.add(KafkaHeaders.DELIVERY_ATTEMPT, "12".getBytes(StandardCharsets.UTF_8));

        assertThat(DomainMessageHeaders.deliveryAttempt(headers)).isEqualTo(12);
    }

    @Test
    @DisplayName("deliveryAttempt 读不到就返回 null，不返回 0 —— 0 次投递在语义上不可能")
    void deliveryAttemptIsNullWhenAbsent() {
        assertThat(DomainMessageHeaders.deliveryAttempt(new RecordHeaders())).isNull();

        Headers empty = new RecordHeaders();
        empty.add(KafkaHeaders.DELIVERY_ATTEMPT, new byte[0]);
        assertThat(DomainMessageHeaders.deliveryAttempt(empty)).isNull();

        Headers garbage = new RecordHeaders();
        garbage.add(KafkaHeaders.DELIVERY_ATTEMPT, "abc".getBytes(StandardCharsets.UTF_8));
        assertThat(DomainMessageHeaders.deliveryAttempt(garbage)).isNull();
    }

    @Test
    @DisplayName("string 与 longValue 都把「头不存在」与「值是空」区分开")
    void absentHeadersAreNullNotEmpty() {
        Headers headers = new RecordHeaders();

        assertThat(DomainMessageHeaders.string(headers, DomainMessageHeaders.MESSAGE_ID)).isNull();
        assertThat(DomainMessageHeaders.longValue(headers, DomainMessageHeaders.OCCURRED_AT)).isNull();

        headers.add(DomainMessageHeaders.OCCURRED_AT, "not-a-number".getBytes(StandardCharsets.UTF_8));
        assertThat(DomainMessageHeaders.longValue(headers, DomainMessageHeaders.OCCURRED_AT)).isNull();
    }

    @Test
    @DisplayName("写入与读出对得上（UTF-8 往返，中文也不变形）")
    void roundTrips() {
        Headers headers = new RecordHeaders();
        headers.add(DomainMessageHeaders.MESSAGE_ID, DomainMessageHeaders.bytes("消息-42"));
        headers.add(DomainMessageHeaders.OCCURRED_AT, DomainMessageHeaders.bytes("1700000000000"));

        assertThat(DomainMessageHeaders.string(headers, DomainMessageHeaders.MESSAGE_ID)).isEqualTo("消息-42");
        assertThat(DomainMessageHeaders.longValue(headers, DomainMessageHeaders.OCCURRED_AT)).isEqualTo(1700000000000L);
    }
}
