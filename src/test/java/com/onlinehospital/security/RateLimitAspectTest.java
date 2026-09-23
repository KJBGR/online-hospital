package com.onlinehospital.security;

import com.onlinehospital.common.BizException;
import com.onlinehospital.common.ErrorCode;
import com.onlinehospital.domain.enums.UserRole;
import com.onlinehospital.service.ratelimit.TokenBucketRateLimiter;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.reflect.MethodSignature;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.lang.reflect.Method;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 切面这一层要验的是**维度选取**：同一个额度池被谁共享、以及拿不到身份时怎么退化。
 *
 * 令牌桶本身的算术不在这里（在 Lua 里，由真 Redis 的集成测试覆盖）。
 * 之所以维度值得单独测，是因为它错了不会报错：桶键拼串少了 usage 前缀，
 * 结果只是「两个接口互相限流」—— 功能全都能跑，只有用户在真实使用中才会撞上。
 */
class RateLimitAspectTest {

    private TokenBucketRateLimiter limiter;
    private RateLimitAspect aspect;

    /** 被限流的样例方法。方法体不会真的执行 —— proceed 由 mock 顶掉。 */
    static class Sample {

        @RateLimit(usage = "sample:user", capacity = 3, refillPerSecond = 1)
        public String perUser() {
            return "body";
        }

        @RateLimit(usage = "sample:ip", capacity = 3, refillPerSecond = 1, by = RateLimit.Subject.IP)
        public String perIp() {
            return "body";
        }

        public String unannotated() {
            return "body";
        }
    }

    @BeforeEach
    void setUp() {
        limiter = mock(TokenBucketRateLimiter.class);
        aspect = new RateLimitAspect(limiter);
    }

    @AfterEach
    void tearDown() {
        CurrentUserHolder.clear();
        RequestContextHolder.resetRequestAttributes();
    }

    private static ProceedingJoinPoint joinPointFor(String methodName) throws Throwable {
        Method method = Sample.class.getMethod(methodName);
        MethodSignature signature = mock(MethodSignature.class);
        when(signature.getMethod()).thenReturn(method);

        ProceedingJoinPoint joinPoint = mock(ProceedingJoinPoint.class);
        when(joinPoint.getSignature()).thenReturn(signature);
        when(joinPoint.proceed()).thenReturn("body");
        return joinPoint;
    }

    private void givenDecision(TokenBucketRateLimiter.Decision decision) {
        when(limiter.tryAcquire(anyString(), anyInt(), anyDouble())).thenReturn(decision);
    }

    private static void withRequest(String remoteAddr, String forwardedFor) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setRemoteAddr(remoteAddr);
        if (forwardedFor != null) {
            request.addHeader("X-Forwarded-For", forwardedFor);
        }
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
    }

    @Test
    @DisplayName("已登录时按用户分桶，键里带 usage 前缀 —— 不带前缀会让不同接口共用一个桶")
    void bucketsByUserWithUsagePrefix() throws Throwable {
        CurrentUserHolder.set(new CurrentUser(42L, UserRole.DOCTOR));
        givenDecision(new TokenBucketRateLimiter.Decision(true, 2, 0, false));

        Object result = aspect.enforce(joinPointFor("perUser"));

        assertThat(result).isEqualTo("body");
        verify(limiter).tryAcquire("sample:user:user:42", 3, 1);
    }

    @Test
    @DisplayName("被拒时抛 429 语义的 BizException，并且**不执行**原方法")
    void deniesWithoutProceeding() throws Throwable {
        CurrentUserHolder.set(new CurrentUser(42L, UserRole.DOCTOR));
        givenDecision(new TokenBucketRateLimiter.Decision(false, 0, 2500, false));
        ProceedingJoinPoint joinPoint = joinPointFor("perUser");

        assertThatThrownBy(() -> aspect.enforce(joinPoint))
                .isInstanceOf(BizException.class)
                .satisfies(ex -> assertThat(((BizException) ex).errorCode()).isEqualTo(ErrorCode.RATE_LIMITED))
                // 消息里必须带等待时间：光说「太频繁」会诱导客户端立刻重试，那正是限流要挡的
                .hasMessageContaining("秒");

        verify(joinPoint, never()).proceed();
    }

    @Test
    @DisplayName("要按用户分桶但没登录 → 退化为按 IP，而不是跳过限流")
    void fallsBackToIpWhenAnonymous() throws Throwable {
        withRequest("10.1.2.3", null);
        givenDecision(new TokenBucketRateLimiter.Decision(true, 2, 0, false));

        aspect.enforce(joinPointFor("perUser"));

        verify(limiter).tryAcquire("sample:user:ip:10.1.2.3", 3, 1);
    }

    @Test
    @DisplayName("按 IP 分桶时取 X-Forwarded-For 的第一跳")
    void usesFirstForwardedHop() throws Throwable {
        withRequest("10.1.2.3", "203.0.113.7, 10.0.0.1");
        givenDecision(new TokenBucketRateLimiter.Decision(true, 2, 0, false));

        aspect.enforce(joinPointFor("perIp"));

        verify(limiter).tryAcquire("sample:ip:ip:203.0.113.7", 3, 1);
    }

    @Test
    @DisplayName("根本没有 HTTP 上下文（任务/消息消费直接调服务）→ 跳过限流，不误伤内部调用")
    void skipsWhenThereIsNoHttpContext() throws Throwable {
        Object result = aspect.enforce(joinPointFor("perUser"));

        assertThat(result).isEqualTo("body");
        verify(limiter, never()).tryAcquire(anyString(), anyInt(), anyDouble());
    }

    @Test
    @DisplayName("切点命中但解析不出注解 → 拒绝，不放行（与 PermissionAspect 的失败方向一致）")
    void refusesWhenAnnotationCannotBeResolved() throws Throwable {
        assertThatThrownBy(() -> aspect.enforce(joinPointFor("unannotated")))
                .isInstanceOf(BizException.class)
                .satisfies(ex -> assertThat(((BizException) ex).errorCode()).isEqualTo(ErrorCode.FORBIDDEN));
    }
}
