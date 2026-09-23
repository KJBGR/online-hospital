package com.onlinehospital.messaging;

import com.onlinehospital.config.RedisKeys;
import com.onlinehospital.domain.entity.ConsumedMessage;
import com.onlinehospital.repository.ConsumedMessageRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 三层去重的编排层。
 *
 * 这个类里最值钱的两条断言不是「挡住了重复」，而是两个方向相反的降级：
 *   - Redis 挂掉时**放行**（去重的第一层是省开销，不是保正确；在这里拒绝等于
 *     「基础设施抖一下，消息就不处理了」）
 *   - 消息没有 messageId 时**放行并报 ERROR**（不假装处理过）
 * 两者都表现为「继续处理」，但它们不该长得一样 —— 所以逐个钉。
 *
 * 落库那一段用的是真 {@link TransactionTemplate}（由 {@code ConsumeDedup} 自己构造，
 * 这里只把事务管理器换成 mock），而不是把事务模板整个 mock 掉：这个类特意要保证的
 * 性质是「catch 摆在事务边界外面」，把模板也 mock 了就验不到了。
 */
class ConsumeDedupTest {

    private static final String TOPIC = KafkaTopics.CONSULTATION_NOTIFY;
    private static final String GROUP = KafkaTopics.GROUP_NOTIFY;
    private static final String MESSAGE_ID = "msg-1";

    private StringRedisTemplate redis;
    private ValueOperations<String, String> valueOps;
    private ConsumedMessageRepository consumedRepository;
    private ConsumeDedup dedup;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        redis = mock(StringRedisTemplate.class);
        valueOps = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(valueOps);
        consumedRepository = mock(ConsumedMessageRepository.class);

        PlatformTransactionManager txManager = mock(PlatformTransactionManager.class);
        when(txManager.getTransaction(any(TransactionDefinition.class))).thenReturn(mock(TransactionStatus.class));

        dedup = new ConsumeDedup(redis, consumedRepository, txManager);
    }

    @Test
    @DisplayName("首次收到：占住第一层，可以处理")
    void firstTimeAcquires() {
        when(consumedRepository.findByTopicAndConsumerGroupAndMessageId(TOPIC, GROUP, MESSAGE_ID))
                .thenReturn(Optional.empty());
        when(valueOps.setIfAbsent(anyString(), eq("1"), any(Duration.class))).thenReturn(true);

        assertThat(dedup.acquire(TOPIC, GROUP, MESSAGE_ID)).isTrue();

        verify(valueOps).setIfAbsent(eq(dedupKey()), eq("1"), any(Duration.class));
    }

    @Test
    @DisplayName("第二层（consumed_message）已处理过 → 不再碰 Redis 直接跳过")
    void secondLayerShortCircuits() {
        when(consumedRepository.findByTopicAndConsumerGroupAndMessageId(TOPIC, GROUP, MESSAGE_ID))
                .thenReturn(Optional.of(new ConsumedMessage()));

        assertThat(dedup.acquire(TOPIC, GROUP, MESSAGE_ID)).isFalse();

        verify(redis, never()).opsForValue();
    }

    @Test
    @DisplayName("第一层（Redis 键）还在 → 跳过（同一条消息的并发重复投递）")
    void firstLayerBlocks() {
        when(consumedRepository.findByTopicAndConsumerGroupAndMessageId(TOPIC, GROUP, MESSAGE_ID))
                .thenReturn(Optional.empty());
        when(valueOps.setIfAbsent(anyString(), eq("1"), any(Duration.class))).thenReturn(false);

        assertThat(dedup.acquire(TOPIC, GROUP, MESSAGE_ID)).isFalse();
    }

    @Test
    @DisplayName("Redis 挂了 → 放行（降级到二三层），不是拒绝")
    void redisFailureDegradesToAllow() {
        when(consumedRepository.findByTopicAndConsumerGroupAndMessageId(TOPIC, GROUP, MESSAGE_ID))
                .thenReturn(Optional.empty());
        when(valueOps.setIfAbsent(anyString(), eq("1"), any(Duration.class)))
                .thenThrow(new RuntimeException("redis down"));

        assertThat(dedup.acquire(TOPIC, GROUP, MESSAGE_ID))
                .as("在去重层拒绝等于让一次 Redis 抖动升级成「消息不处理」，方向错了")
                .isTrue();
    }

    @Test
    @DisplayName("没有 messageId → 放行并报 ERROR：把「这条没有去重」说出来，不假装处理过")
    void missingMessageIdIsReportedNotFaked() {
        assertThat(dedup.acquire(TOPIC, GROUP, null)).isTrue();
        assertThat(dedup.acquire(TOPIC, GROUP, "  ")).isTrue();

        verify(consumedRepository, never()).findByTopicAndConsumerGroupAndMessageId(any(), any(), any());
    }

    @Test
    @DisplayName("业务成功之后落第二层")
    void markConsumedWritesTheSecondLayer() {
        dedup.markConsumed(TOPIC, GROUP, MESSAGE_ID);

        verify(consumedRepository).insertConsumed(MESSAGE_ID, TOPIC, GROUP);
    }

    @Test
    @DisplayName("第二层唯一键冲突（并发重复）被接住，不抛出去")
    void duplicateKeyIsSwallowed() {
        doThrow(new DataIntegrityViolationException("duplicate"))
                .when(consumedRepository).insertConsumed(MESSAGE_ID, TOPIC, GROUP);

        dedup.markConsumed(TOPIC, GROUP, MESSAGE_ID);
        // 到这里没抛异常就算通过。抛出去的话，一次正常的并发重复会被伪装成服务器错误 ——
        // 而它发生在事务提交时，报出来是 UnexpectedRollbackException，与真因毫无关系。
    }

    @Test
    @DisplayName("第二层落库失败也只记日志：它挂了不该把一条已经处理成功的消息判成失败")
    void secondLayerFailureDoesNotFailTheMessage() {
        doThrow(new RuntimeException("db down")).when(consumedRepository).insertConsumed(MESSAGE_ID, TOPIC, GROUP);

        dedup.markConsumed(TOPIC, GROUP, MESSAGE_ID);
    }

    @Test
    @DisplayName("失败路径把第一层的键还回去 —— 不还的话，重试会看到自己留下的键、判定已处理、直接跳过")
    void releaseDeletesTheFirstLayerKey() {
        dedup.release(TOPIC, GROUP, MESSAGE_ID);

        verify(redis).delete(dedupKey());
    }

    @Test
    @DisplayName("释放失败只记 warn：最坏是这个键在 TTL 内挡住重试，而死信机制已经把失败暴露出来了")
    void releaseFailureIsOnlyAWarning() {
        when(redis.delete(anyString())).thenThrow(new RuntimeException("redis down"));

        dedup.release(TOPIC, GROUP, MESSAGE_ID);
    }

    private String dedupKey() {
        return RedisKeys.kafkaDedup(TOPIC, GROUP, MESSAGE_ID);
    }
}
