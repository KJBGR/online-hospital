package com.onlinehospital.service.ratelimit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 限流器的**解释层**测试：把 Lua 的返回值翻译成 Decision 的那一段，以及各种
 * 「Redis 没给出可解释的答案」时的行为。
 *
 * 令牌桶的算术本身在这里验不了（它全在 Lua 里），那是
 * {@code TokenBucketRateLimiterRedisTest} 的职责 —— 跑真 Redis、真脚本。
 * 两者不重叠：这个类管「拿到答案怎么解读」，那个类管「答案算得对不对」。
 *
 * 重点在降级的三条路径。它们共同的性质是**全部放行**，而放行是最不容易被发现的那种错 ——
 * 所以这里不只断言返回值，也断言确实走了降级分支（{@code degraded}）。
 */
class TokenBucketRateLimiterTest {

    private StringRedisTemplate redis;
    private TokenBucketRateLimiter limiter;

    @BeforeEach
    void setUp() {
        redis = mock(StringRedisTemplate.class);
        limiter = new TokenBucketRateLimiter(redis);
    }

    @SuppressWarnings("unchecked")
    private void givenScriptReturns(List<?> result) {
        when(redis.execute(any(RedisScript.class), anyList(), any(), any(), any(), any()))
                .thenReturn(result);
    }

    @SuppressWarnings("unchecked")
    private void givenScriptThrows(RuntimeException ex) {
        when(redis.execute(any(RedisScript.class), anyList(), any(), any(), any(), any()))
                .thenThrow(ex);
    }

    @Test
    @DisplayName("Lua 说放行 → 放行，并带回剩余令牌数")
    void allowsWhenScriptAllows() {
        givenScriptReturns(List.of(1L, 4L, 0L));

        TokenBucketRateLimiter.Decision decision = limiter.tryAcquire("t:user:1", 5, 1);

        assertThat(decision.allowed()).isTrue();
        assertThat(decision.remaining()).isEqualTo(4);
        assertThat(decision.degraded()).as("正常判定不该被标成降级").isFalse();
    }

    @Test
    @DisplayName("Lua 说拒绝 → 拒绝，并把等待时间带出去")
    void deniesWhenScriptDenies() {
        givenScriptReturns(List.of(0L, 0L, 2500L));

        TokenBucketRateLimiter.Decision decision = limiter.tryAcquire("t:user:1", 5, 1);

        assertThat(decision.allowed()).isFalse();
        assertThat(decision.retryAfterMs()).isEqualTo(2500);
        assertThat(decision.degraded()).isFalse();
    }

    @Test
    @DisplayName("被拒但等待时间算成 0 → 兜一个 1 秒，不能让客户端拿到「等 0 秒后重试」")
    void neverTellsTheClientToRetryAfterZeroSeconds() {
        givenScriptReturns(List.of(0L, 0L, 0L));

        TokenBucketRateLimiter.Decision decision = limiter.tryAcquire("t:user:1", 5, 1);

        assertThat(decision.allowed()).isFalse();
        assertThat(decision.retryAfterMs()).isGreaterThanOrEqualTo(1000);
    }

    @Test
    @DisplayName("Redis 调用抛异常 → 放行，但标成降级（限流挂了不能升级成全站不可用）")
    void failsOpenWhenRedisThrows() {
        givenScriptThrows(new RuntimeException("connection refused"));

        TokenBucketRateLimiter.Decision decision = limiter.tryAcquire("t:user:1", 5, 1);

        assertThat(decision.allowed()).isTrue();
        assertThat(decision.degraded()).isTrue();
    }

    @Test
    @DisplayName("脚本返回 null 或形状不对 → 放行并标降级（有人改 Lua 忘了改这边时，方向必须是「不拦」）")
    void failsOpenWhenScriptShapeIsWrong() {
        givenScriptReturns(null);
        assertThat(limiter.tryAcquire("t:user:1", 5, 1).degraded()).isTrue();

        givenScriptReturns(List.of(1L, 2L));
        TokenBucketRateLimiter.Decision shortResult = limiter.tryAcquire("t:user:1", 5, 1);
        assertThat(shortResult.allowed()).isTrue();
        assertThat(shortResult.degraded()).isTrue();
    }

    @Test
    @DisplayName("参数非法 → 放行并标降级（注解写错要让接口继续可用，同时留下 error 日志）")
    void failsOpenOnIllegalParameters() {
        assertThat(limiter.tryAcquire("t:user:1", 0, 1).degraded()).isTrue();
        assertThat(limiter.tryAcquire("t:user:1", 5, 0).degraded()).isTrue();
        assertThat(limiter.tryAcquire("t:user:1", 5, Double.NaN).degraded()).isTrue();
        assertThat(limiter.tryAcquire(null, 5, 1).degraded()).isTrue();
        assertThat(limiter.tryAcquire("  ", 5, 1).degraded()).isTrue();
    }
}
