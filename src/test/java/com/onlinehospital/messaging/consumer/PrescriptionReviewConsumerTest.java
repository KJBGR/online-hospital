package com.onlinehospital.messaging.consumer;

import com.onlinehospital.common.BizException;
import com.onlinehospital.common.ErrorCode;
import com.onlinehospital.messaging.ConsumeDedup;
import com.onlinehospital.messaging.DomainMessageHeaders;
import com.onlinehospital.messaging.KafkaTopics;
import com.onlinehospital.messaging.payload.ReviewTask;
import com.onlinehospital.service.prescription.PrescriptionService;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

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
 * 重审任务的消费侧。要钉住的是三种结局各自的**去重动作** ——
 * 业务对不对是 {@code PrescriptionService} 的事，这里管的是「这条消息在去重账本上算不算处理过」。
 *
 * 三种结局：
 *   - 真的审了          → markConsumed
 *   - 处方已经不在待审  → markConsumed（目标已达成，算成功）
 *   - 其他失败          → release + 抛出（让错误处理器重试，最后进死信）
 *
 * 第二条是本类里最容易做错的地方。把它当失败，每一条重复/过期消息都会走满 4 次退避
 * 再进死信，死信表会被「本来就不需要做任何事」的记录淹没。
 */
class PrescriptionReviewConsumerTest {

    private static final String TOPIC = KafkaTopics.PRESCRIPTION_REVIEW;
    private static final String GROUP = KafkaTopics.GROUP_REVIEW;
    private static final Long PRESCRIPTION_ID = 88L;
    private static final String MESSAGE_ID = "msg-88";

    private ConsumeDedup dedup;
    private PrescriptionService prescriptionService;
    private PrescriptionReviewConsumer consumer;

    @BeforeEach
    void setUp() {
        dedup = mock(ConsumeDedup.class);
        prescriptionService = mock(PrescriptionService.class);
        consumer = new PrescriptionReviewConsumer(dedup, prescriptionService);
        when(dedup.acquire(eq(TOPIC), eq(GROUP), anyString())).thenReturn(true);
    }

    @Test
    @DisplayName("审成功 → 落第二层，不释放")
    void happyPath() {
        consumer.onReviewTask(record(new ReviewTask(PRESCRIPTION_ID, 42L, "一维异常")));

        verify(prescriptionService).reReview(PRESCRIPTION_ID);
        verify(dedup).markConsumed(TOPIC, GROUP, MESSAGE_ID);
        verify(dedup, never()).release(any(), any(), any());
    }

    @Test
    @DisplayName("处方已不在待审 → 按成功处理：这条任务要的结果（处方有结论）已经达成")
    void alreadyReviewedCountsAsSuccess() {
        when(prescriptionService.reReview(PRESCRIPTION_ID))
                .thenThrow(new BizException(ErrorCode.ILLEGAL_STATE_TRANSITION, "处方当前为 APPROVED，只有待审处方可以审方"));

        consumer.onReviewTask(record(new ReviewTask(PRESCRIPTION_ID, 42L, "一维异常")));

        verify(dedup).markConsumed(TOPIC, GROUP, MESSAGE_ID);
        verify(dedup, never()).release(any(), any(), any());
    }

    @Test
    @DisplayName("处方不存在 → 释放并抛出：这是真需要人看的东西，让它走完重试进死信")
    void notFoundIsARealFailure() {
        when(prescriptionService.reReview(PRESCRIPTION_ID))
                .thenThrow(new BizException(ErrorCode.NOT_FOUND, "处方不存在"));

        assertThatThrownBy(() -> consumer.onReviewTask(record(new ReviewTask(PRESCRIPTION_ID, 42L, null))))
                .isInstanceOf(BizException.class);

        verify(dedup).release(TOPIC, GROUP, MESSAGE_ID);
        verify(dedup, never()).markConsumed(any(), any(), any());
    }

    @Test
    @DisplayName("基础设施异常 → 释放并抛出，否则重试会被自己上一轮留下的键挡住")
    void transientFailureReleasesTheKey() {
        when(prescriptionService.reReview(PRESCRIPTION_ID)).thenThrow(new RuntimeException("db down"));

        assertThatThrownBy(() -> consumer.onReviewTask(record(new ReviewTask(PRESCRIPTION_ID, 42L, null))))
                .isInstanceOf(RuntimeException.class);

        verify(dedup).release(TOPIC, GROUP, MESSAGE_ID);
    }

    @Test
    @DisplayName("重复消息在去重层就被挡住 → 一次都不调业务")
    void duplicatesNeverReachTheService() {
        when(dedup.acquire(eq(TOPIC), eq(GROUP), anyString())).thenReturn(false);

        consumer.onReviewTask(record(new ReviewTask(PRESCRIPTION_ID, 42L, null)));

        verify(prescriptionService, never()).reReview(any());
    }

    @Test
    @DisplayName("任务里没有处方 id → 抛出去让错误处理器送死信，不安静地 ack 掉")
    void malformedTaskGoesToTheDeadLetter() {
        assertThatThrownBy(() -> consumer.onReviewTask(record(null)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("prescriptionId");

        verify(prescriptionService, never()).reReview(any());
    }

    private ConsumerRecord<String, ReviewTask> record(ReviewTask value) {
        ConsumerRecord<String, ReviewTask> record =
                new ConsumerRecord<>(TOPIC, 0, 0L, String.valueOf(PRESCRIPTION_ID), value);
        record.headers().add(DomainMessageHeaders.MESSAGE_ID,
                DomainMessageHeaders.bytes(MESSAGE_ID));
        return record;
    }
}
