package com.onlinehospital.service.deadletter;

import com.onlinehospital.common.BizException;
import com.onlinehospital.domain.entity.DeadLetter;
import com.onlinehospital.domain.enums.DeadLetterStatus;
import com.onlinehospital.messaging.EventPublisher;
import com.onlinehospital.messaging.KafkaTopics;
import com.onlinehospital.repository.DeadLetterRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;

import java.time.LocalDateTime;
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
 * 死信的处置动作。
 *
 * 这里唯一真正危险的操作是**重投**，所以断言集中在它身上，且集中在三件事上：
 *   1. 复用的是原 messageId（换新 id 会让「重投一条其实已经成功的消息」真的再跑一遍业务）
 *   2. 投递排在改状态**之前**（反过来一旦投递失败，那行会写着「已重投」而消息丢了）
 *   3. 只有 PENDING 能重投，且 topic 必须在登记表里 —— 否则这里就是一条往任意 topic 写消息的通道
 */
class DeadLetterServiceTest {

    private DeadLetterRepository deadLetterRepository;
    private EventPublisher eventPublisher;
    private DeadLetterService deadLetterService;

    @BeforeEach
    void setUp() {
        deadLetterRepository = mock(DeadLetterRepository.class);
        eventPublisher = mock(EventPublisher.class);
        deadLetterService = new DeadLetterService(deadLetterRepository, eventPublisher);
    }

    @Test
    @DisplayName("重投复用原 messageId 与原 payload —— 先去重表里认过，才不会重复产生业务效果")
    void replayKeepsTheOriginalMessageId() {
        when(deadLetterRepository.findById(9L)).thenReturn(Optional.of(pending()));
        when(deadLetterRepository.markReplayed(eq(9L), any(LocalDateTime.class))).thenReturn(1);

        assertThat(deadLetterService.replay(9L)).isTrue();

        ArgumentCaptor<Object> payload = ArgumentCaptor.forClass(Object.class);
        verify(eventPublisher).publish(
                eq(KafkaTopics.PRESCRIPTION_REVIEW), eq("88"), eq("msg-original"), payload.capture());
        assertThat(sentPayload(payload))
                .as("原消息体必须原样投出去，不能重新构造")
                .containsEntry("prescriptionId", 88);
    }

    @Test
    @DisplayName("先投递后改状态 —— 顺序反了就会出现「状态是已重投、消息其实没发出去」")
    void publishHappensBeforeTheStatusChange() {
        when(deadLetterRepository.findById(9L)).thenReturn(Optional.of(pending()));
        when(deadLetterRepository.markReplayed(eq(9L), any(LocalDateTime.class))).thenReturn(1);

        deadLetterService.replay(9L);

        var ordered = org.mockito.Mockito.inOrder(eventPublisher, deadLetterRepository);
        ordered.verify(eventPublisher).publish(anyString(), anyString(), anyString(), any());
        ordered.verify(deadLetterRepository).markReplayed(eq(9L), any(LocalDateTime.class));
    }

    @Test
    @DisplayName("归档里没有 messageId 才生成新的（那种消息本来就没有去重能力，至少别往去重表塞 null）")
    void replayGeneratesAnIdOnlyWhenTheArchiveHasNone() {
        DeadLetter noId = pending();
        noId.setMessageId(null);
        when(deadLetterRepository.findById(9L)).thenReturn(Optional.of(noId));
        when(deadLetterRepository.markReplayed(eq(9L), any(LocalDateTime.class))).thenReturn(1);

        deadLetterService.replay(9L);

        ArgumentCaptor<String> messageId = ArgumentCaptor.forClass(String.class);
        verify(eventPublisher).publish(anyString(), anyString(), messageId.capture(), any());
        assertThat(messageId.getValue()).isNotBlank();
    }

    @Test
    @DisplayName("已经处置过的死信不再重投，也不发消息")
    void replayRefusesAnythingButPending() {
        DeadLetter replayed = pending();
        replayed.setStatus(DeadLetterStatus.REPLAYED);
        when(deadLetterRepository.findById(9L)).thenReturn(Optional.of(replayed));

        assertThat(deadLetterService.replay(9L)).isFalse();

        verify(eventPublisher, never()).publish(anyString(), anyString(), anyString(), any());
        verify(deadLetterRepository, never()).markReplayed(any(), any());
    }

    @Test
    @DisplayName("topic 不在登记表里 → 抛异常且不发消息（库里的字符串不能直接当成投递目标）")
    void replayRefusesAnUnregisteredTopic() {
        DeadLetter unknown = pending();
        unknown.setTopic("some.topic.someone.typed");
        when(deadLetterRepository.findById(9L)).thenReturn(Optional.of(unknown));

        assertThatThrownBy(() -> deadLetterService.replay(9L))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("some.topic.someone.typed");

        verify(eventPublisher, never()).publish(anyString(), anyString(), anyString(), any());
    }

    @Test
    @DisplayName("重投不存在的死信 → 404，不是安静地返回 false")
    void replayOfAMissingRowIsNotFound() {
        when(deadLetterRepository.findById(404L)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> deadLetterService.replay(404L))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("404");
    }

    @Test
    @DisplayName("丢弃走 CAS：只有 PENDING 会被改成 DISCARDED")
    void discardIsACompareAndSet() {
        when(deadLetterRepository.markStatus(9L, DeadLetterStatus.PENDING, DeadLetterStatus.DISCARDED)).thenReturn(1);

        assertThat(deadLetterService.discard(9L)).isTrue();

        verify(deadLetterRepository).markStatus(9L, DeadLetterStatus.PENDING, DeadLetterStatus.DISCARDED);
    }

    @Test
    @DisplayName("重复丢弃返回 false：没改任何东西，但这不是错误")
    void discardIsIdempotent() {
        when(deadLetterRepository.markStatus(any(), any(), any())).thenReturn(0);

        assertThat(deadLetterService.discard(9L)).isFalse();
    }

    @Test
    @DisplayName("三个状态的计数各自查一次，不把没查到的当成 0 悄悄糊过去")
    void countsQueryEveryStatus() {
        when(deadLetterRepository.countByStatus(DeadLetterStatus.PENDING)).thenReturn(3L);
        when(deadLetterRepository.countByStatus(DeadLetterStatus.REPLAYED)).thenReturn(1L);
        when(deadLetterRepository.countByStatus(DeadLetterStatus.DISCARDED)).thenReturn(7L);

        assertThat(deadLetterService.counts())
                .containsEntry(DeadLetterStatus.PENDING, 3L)
                .containsEntry(DeadLetterStatus.REPLAYED, 1L)
                .containsEntry(DeadLetterStatus.DISCARDED, 7L);
    }

    @Test
    @DisplayName("不传状态看全部（默认只看 PENDING 会把已处置的藏起来）")
    void listWithoutStatusReturnsEverything() {
        Pageable pageable = PageRequest.of(0, 20);
        when(deadLetterRepository.findAllByOrderByCreatedAtDesc(pageable))
                .thenReturn(new PageImpl<>(java.util.List.of()));

        deadLetterService.list(null, pageable);

        verify(deadLetterRepository).findAllByOrderByCreatedAtDesc(pageable);
        verify(deadLetterRepository, never()).findByStatusOrderByCreatedAtDesc(any(), any());
    }

    /**
     * 投出去的 payload 是 {@code Object}（生产者的签名如此），这里断言前收窄成 Map。
     * 不收窄的话 {@code Map<?, ?>} 的 {@code containsEntry} 要的是一个捕获类型，
     * 连字面量都传不进去 —— 校验的是「是不是 Map」，那就直接写成一次转换。
     */
    @SuppressWarnings("unchecked")
    private Map<String, Object> sentPayload(ArgumentCaptor<Object> captor) {
        assertThat(captor.getValue()).isInstanceOf(Map.class);
        return (Map<String, Object>) captor.getValue();
    }

    private DeadLetter pending() {
        DeadLetter dead = new DeadLetter();
        dead.setId(9L);
        dead.setTopic(KafkaTopics.PRESCRIPTION_REVIEW);
        dead.setConsumerGroup(KafkaTopics.GROUP_REVIEW);
        dead.setMessageKey("88");
        dead.setMessageId("msg-original");
        dead.setPayload(Map.of("prescriptionId", 88, "reason", "一维异常"));
        dead.setErrorClass("com.onlinehospital.common.BizException");
        dead.setErrorMessage("处方不存在");
        dead.setAttempts(1);
        dead.setStatus(DeadLetterStatus.PENDING);
        return dead;
    }
}
