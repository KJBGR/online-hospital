package com.onlinehospital.security;

import com.onlinehospital.common.BizException;
import com.onlinehospital.common.ErrorCode;
import com.onlinehospital.service.ratelimit.TokenBucketRateLimiter;
import jakarta.servlet.http.HttpServletRequest;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.annotation.AnnotationUtils;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.util.Optional;

/**
 * {@link RateLimit} 的执行者。
 *
 * <b>@Order(10) 让它排在 {@link PermissionAspect} 前面（后者用默认的最低优先级）。</b>
 * 顺序不是风格问题：限流先于鉴权，意味着未登录的洪峰在进入权限判定之前就被挡掉，
 * 不会走到每次都要查身份的路径上。反过来（先鉴权再限流）会让攻击流量承担完整的
 * 鉴权开销 —— 限流本该是最便宜的那一道。
 *
 * <b>只有 {@code @annotation} 一个切点，没有 {@code @within}。</b>
 * {@link RateLimit} 的 {@code @Target} 就限定了 METHOD，类上写不出来。
 * {@link PermissionAspect} 那边两个切点都要，是因为它必须处理「注解写了但解析不到」
 * 的情形；这里不存在那种情形 —— 切点命中即注解存在。
 */
@Aspect
@Component
@Order(10)
public class RateLimitAspect {

    private static final Logger log = LoggerFactory.getLogger(RateLimitAspect.class);

    private final TokenBucketRateLimiter limiter;

    public RateLimitAspect(TokenBucketRateLimiter limiter) {
        this.limiter = limiter;
    }

    @Around("@annotation(com.onlinehospital.security.RateLimit)")
    public Object enforce(ProceedingJoinPoint joinPoint) throws Throwable {
        RateLimit rateLimit = resolve(joinPoint);
        if (rateLimit == null) {
            log.error("切点命中但解析不出 @RateLimit，按拒绝处理: {}", joinPoint.getSignature());
            throw new BizException(ErrorCode.FORBIDDEN);
        }

        String subject = subjectOf(rateLimit);
        if (subject == null) {
            // 拿不到身份维度：这条调用不是 HTTP 请求（定时任务、消息消费直接调服务），
            // 或者容器没给 remoteAddr。放行并记 debug —— 面向外部请求的限流不该
            // 去惩罚内部调用，而内部调用重入的防护在它们自己的 CAS / 幂等键上。
            log.debug("无法确定限流维度，跳过限流 usage={}", rateLimit.usage());
            return joinPoint.proceed();
        }

        TokenBucketRateLimiter.Decision decision =
                limiter.tryAcquire(subject, rateLimit.capacity(), rateLimit.refillPerSecond());

        if (!decision.allowed()) {
            // 把等待时间写进消息：客户端拿到的 429 若是光秃秃的一句「太频繁」，
            // 绝大多数实现会选择立刻重试 —— 那正是限流要挡的行为。
            throw new BizException(ErrorCode.RATE_LIMITED,
                    "请求过于频繁，请 %d 秒后重试".formatted(Math.max(1, decision.retryAfterMs() / 1000)));
        }
        return joinPoint.proceed();
    }

    /**
     * 拼出桶键里「谁」这一半。
     *
     * {@code Subject.USER} 但当前未登录时**退化为 IP**，不是跳过限流。理由：
     * 这是同一个接口的同一个额度池，跳过等于给未登录流量开了一条无限制的通道，
     * 而它恰恰是最需要限的那一类。退化成 IP 是收紧而不是放松。
     */
    private String subjectOf(RateLimit rateLimit) {
        String identity = null;
        if (rateLimit.by() == RateLimit.Subject.USER) {
            identity = CurrentUserHolder.find()
                    .map(user -> "user:" + user.userId())
                    .orElse(null);
        }
        if (identity == null) {
            identity = clientIp().map(ip -> "ip:" + ip).orElse(null);
        }
        return identity == null ? null : rateLimit.usage() + ":" + identity;
    }

    private Optional<String> clientIp() {
        RequestAttributes attributes = RequestContextHolder.getRequestAttributes();
        if (!(attributes instanceof ServletRequestAttributes servletAttributes)) {
            return Optional.empty();
        }
        HttpServletRequest request = servletAttributes.getRequest();

        String forwarded = request.getHeader("X-Forwarded-For");
        if (forwarded != null && !forwarded.isBlank()) {
            // 取第一跳（最靠近客户端的那个）。这个头可以被客户端伪造，所以按 IP 分桶
            // 从来不是一道硬防线 —— 见 @RateLimit 的类注释，那里写了它的边界。
            String first = forwarded.split(",")[0].trim();
            if (!first.isEmpty()) {
                return Optional.of(first);
            }
        }
        return Optional.ofNullable(request.getRemoteAddr());
    }

    private RateLimit resolve(ProceedingJoinPoint joinPoint) {
        return AnnotationUtils.findAnnotation(
                ((org.aspectj.lang.reflect.MethodSignature) joinPoint.getSignature()).getMethod(),
                RateLimit.class);
    }
}
