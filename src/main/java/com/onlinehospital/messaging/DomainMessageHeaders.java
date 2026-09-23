package com.onlinehospital.messaging;

import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.header.Headers;
import org.springframework.kafka.support.KafkaHeaders;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Instant;

/**
 * 消息的元数据走 Kafka header，消息体就是纯粹的业务 load —— 信封不套在 value 里。
 *
 * <b>为什么不把 messageId 放在 payload 的字段里。</b>
 * 那样每个 payload 记录都得带一个与自己业务无关的字段，而消费端要靠它去重 ——
 * 等于每个消费者都得记得「先读 payload.messageId」。放在 header 里，
 * 去重逻辑在监听器外面统一做，业务处理器拿到的就是干净的业务对象。
 *
 * <b>不依赖 JSON 的 {@code __TypeId__} 反序列化到具体类型</b>，每个监听器显式声明
 * 自己期望的类型（见 {@code KafkaConsumerConfig}）。类型头是个隐式契约：
 * 生产端改个类名就能让消费端在运行期反序列化失败，而编译期一点提示都没有。
 */
public final class DomainMessageHeaders {

    /** 去重键。**同一条业务消息重投时必须复用同一个值** —— 这是三层去重能成立的前提。 */
    public static final String MESSAGE_ID = "oh-message-id";

    /** 业务发生时间（epoch 毫秒）。用 long 而不是 ISO 字符串：不依赖序列化侧的 JSR310 模块是否注册。 */
    public static final String OCCURRED_AT = "oh-occurred-at";

    private DomainMessageHeaders() {
    }

    public static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    public static byte[] nowEpochMillis() {
        return bytes(String.valueOf(Instant.now().toEpochMilli()));
    }

    /** 读不到就返回 null —— 调用方必须能区分「header 缺失」和「值是空串」。 */
    public static String string(Headers headers, String name) {
        Header header = headers.lastHeader(name);
        return header == null ? null : new String(header.value(), StandardCharsets.UTF_8);
    }

    public static Long longValue(Headers headers, String name) {
        String raw = string(headers, name);
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return Long.parseLong(raw);
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    /**
     * 投递次数（含首次），由 Spring Kafka 在容器里写。
     *
     * **不能用 {@link #string} 读**：它的值是 4 字节的 int 二进制，不是 UTF-8 文本 ——
     * 当成字符串解出来是乱码，{@code Long.parseLong} 只会安静地返回 null，
     * 于是死信表里的 attempts 永远缺一栏，而没有任何地方报错。
     *
     * 两种编码都支持：4 字节按二进制解，其余长度按文本解。这样即使将来
     * 换成一个写文本头的生产者，读到的也仍然是次数而不是 null。
     *
     * @return 读不到返回 null（调用方必须区分「没有这个头」和「次数是 0」）
     */
    public static Integer deliveryAttempt(Headers headers) {
        Header header = headers.lastHeader(KafkaHeaders.DELIVERY_ATTEMPT);
        if (header == null) {
            return null;
        }
        byte[] raw = header.value();
        if (raw == null || raw.length == 0) {
            return null;
        }
        if (raw.length == Integer.BYTES) {
            return ByteBuffer.wrap(raw).getInt();
        }
        try {
            return Integer.parseInt(new String(raw, StandardCharsets.UTF_8));
        } catch (NumberFormatException ex) {
            return null;
        }
    }
}
