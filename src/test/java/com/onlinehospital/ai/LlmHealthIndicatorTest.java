package com.onlinehospital.ai;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.Status;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@code /actuator/health} 里的 llm 栏。
 *
 * 用 mock 的 {@link LlmClient} 而不是真客户端：这个类的全部职责就是「把客户端已有的状态翻译成一栏」，
 * 而它**必须不发网络请求**（探测本身会变成它要报告的那个故障）。mock 顺便把这一点验死了 ——
 * 只要有人往里加一次真调用，这里就得改。
 */
class LlmHealthIndicatorTest {

    private LlmClient llmClient;
    private LlmHealthIndicator indicator;

    @BeforeEach
    void setUp() {
        llmClient = mock(LlmClient.class);
        indicator = new LlmHealthIndicator(llmClient);
    }

    @Test
    @DisplayName("关着 = UP，并说明这是预期状态（不是故障，别让人去修一个没坏的东西）")
    void disabledIsUpWithAnExplanation() {
        when(llmClient.enabled()).thenReturn(false);

        Health health = indicator.health();

        assertThat(health.getStatus()).isEqualTo(Status.UP);
        assertThat(health.getDetails()).containsEntry("state", "disabled");
    }

    @Test
    @DisplayName("配了开关却没配 key = DOWN：配置错误不会自愈，重试没有意义，必须显眼")
    void enabledWithoutAKeyIsDown() {
        when(llmClient.enabled()).thenReturn(true);
        when(llmClient.configured()).thenReturn(false);

        Health health = indicator.health();

        assertThat(health.getStatus()).isEqualTo(Status.DOWN);
        assertThat(health.getDetails()).containsEntry("state", "misconfigured");
        // 这一栏不该去问「最近一次失败是什么」——压根没调用过，也永远调不通
        verify(llmClient, never()).lastFailure();
    }

    @Test
    @DisplayName("可用但还没调用过 = UP + ready。没调用过就没有证据，这一栏不假装验证过")
    void readyWithoutEvidence() {
        when(llmClient.enabled()).thenReturn(true);
        when(llmClient.configured()).thenReturn(true);
        when(llmClient.model()).thenReturn("qwen-plus");

        Health health = indicator.health();

        assertThat(health.getStatus()).isEqualTo(Status.UP);
        assertThat(health.getDetails()).containsEntry("state", "ready").containsEntry("model", "qwen-plus");
    }

    @Test
    @DisplayName("最近一次调用失败 = DOWN，并把成因原样带出来（reason / 状态码 / 可重试）")
    void lastFailureIsSurfaced() {
        when(llmClient.enabled()).thenReturn(true);
        when(llmClient.configured()).thenReturn(true);
        when(llmClient.lastFailure()).thenReturn(new LlmUnavailableException(
                LlmUnavailableException.Reason.HTTP_ERROR, 429, "模型服务返回 429: throttled"));

        Health health = indicator.health();

        assertThat(health.getStatus()).isEqualTo(Status.DOWN);
        assertThat(health.getDetails())
                .containsEntry("state", "degraded")
                .containsEntry("reason", "HTTP_ERROR")
                .containsEntry("httpStatus", 429)
                .containsEntry("retryable", true);
    }

    @Test
    @DisplayName("不重试的失败也照实报 retryable=false —— 「等一会儿会好」和「得改配置」不能长一样")
    void nonRetryableFailureIsReportedAsSuch() {
        when(llmClient.enabled()).thenReturn(true);
        when(llmClient.configured()).thenReturn(true);
        when(llmClient.lastFailure()).thenReturn(new LlmUnavailableException(
                LlmUnavailableException.Reason.NO_API_KEY, "key 为空"));

        assertThat(indicator.health().getDetails()).containsEntry("retryable", false);
    }

    @Test
    @DisplayName("失败后恢复 = 回到 UP（健康检查必须能自己好，否则它会永远停在 DOWN 上）")
    void recoversAfterASuccess() {
        when(llmClient.enabled()).thenReturn(true);
        when(llmClient.configured()).thenReturn(true);
        when(llmClient.model()).thenReturn("qwen-plus");
        // 链式 thenReturn 而不是 thenReturn(ex, null)：后者是 varargs 的「首值 + 其余」重载，
        // 末位那个裸 null 让编译器只能挑出类型不精确的重载（javac 会为此报
        // "non-varargs call of varargs method"）。转成单参重载既让意图显式 ——
        // 「第一次抛超时，之后就正常了」—— 也把这条告警消掉。
        when(llmClient.lastFailure())
                .thenReturn(new LlmUnavailableException(LlmUnavailableException.Reason.TIMEOUT, "超时"))
                .thenReturn((LlmUnavailableException) null);
        when(llmClient.lastSuccessAt()).thenReturn(Instant.parse("2026-09-23T10:00:00Z"));

        assertThat(indicator.health().getStatus()).isEqualTo(Status.DOWN);
        Health recovered = indicator.health();

        assertThat(recovered.getStatus()).isEqualTo(Status.UP);
        assertThat(recovered.getDetails())
                .containsEntry("state", "ready")
                .containsEntry("lastSuccessAt", "2026-09-23T10:00:00Z");
    }
}
