package com.onlinehospital.service.ratelimit;

import com.onlinehospital.config.RedisKeys;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * 令牌桶限流器。判定逻辑全在 {@code lua/rate_limit_token_bucket.lua} 里 ——
 * 这个类只负责把参数递进去、把结果解释成人话。
 *
 * <b>Redis 不可用时放行（fail-open），并用 ERROR 级别记下来。</b>
 * 这是刻意的：限流是「防滥用」而不是「保正确」。挂号、开方、审方的正确性由 DB 的
 * 唯一键与 CAS 保证，限流挂了不会让数据错。反过来若在这里拒绝，一次 Redis 抖动
 * 就会升级成全院停诊 —— 用一个次要机制去换主要功能的可用性，划不来。
 *
 * 但放行必须是**响的**：所以用 ERROR + 显式措辞，而不是 debug。一个静默失效的限流层
 * 与没有限流层的区别，只在于出事时你会不会去查它。
 */
@Service
public class TokenBucketRateLimiter {

    private static final Logger log = LoggerFactory.getLogger(TokenBucketRateLimiter.class);

    /**
     * 一次限流判定的结果。
     *
     * {@code degraded} 单列一个字段而不是塞进 allowed：调用方（切面）要能分辨
     * 「限流层说可以」和「限流层没说话，我们放行了」。两者对请求的处置相同，
     * 但对可观测性完全不同 —— 前者是正常，后者是要报警的。
     */
    public record Decision(boolean allowed, long remaining, long retryAfterMs, boolean degraded) {

        static Decision allow(long remaining) {
            return new Decision(true, remaining, 0, false);
        }

        static Decision deny(long retryAfterMs) {
            return new Decision(false, 0, retryAfterMs, false);
        }

        static Decision failOpen() {
            return new Decision(true, -1, 0, true);
        }
    }

    private final StringRedisTemplate redis;
    private final RedisScript<List> script;

    public TokenBucketRateLimiter(StringRedisTemplate redis) {
        this.redis = redis;
        this.script = load("lua/rate_limit_token_bucket.lua");
    }

    /**
     * 把脚本读成字符串再交给 {@link RedisScript#of}，**不要**用
     * {@code DefaultRedisScript.setLocation(Resource)}。
     *
     * <p>后者每次 {@code execute} 都会调一次 {@code getSha1()}，而 Resource 源的
     * {@code getSha1()} 不缓存 —— 每次都重新打开 classpath 文件、读完、再算一遍 SHA1。
     * String 源走 {@code StaticScriptSource}，sha1 算一次就留住。与
     * {@code SlotStockService} 同一写法，那边 2026-09-24 实测过：Resource 源每次多烧上百微秒。
     * 限流是每个受限请求都要走的一跳，同样吃这个亏。
     */
    private static RedisScript<List> load(String classpathLocation) {
        try (InputStream in = new ClassPathResource(classpathLocation).getInputStream()) {
            return RedisScript.of(new String(in.readAllBytes(), StandardCharsets.UTF_8), List.class);
        } catch (IOException ex) {
            // 读不出来就没有限流，启动时就该炸
            throw new IllegalStateException("Lua 脚本读不出来：" + classpathLocation, ex);
        }
    }

    /**
     * 消耗一个令牌。
     *
     * @param subject           桶的归属，形如 {@code "book:user:42"}。**必须带用途前缀**，
     *                          否则「登录的桶」和「挂号的桶」会共用一个 —— 用户在登录页
     *                          试错几次密码，挂号就被限住了，而日志上看不出任何关联。
     * @param capacity          突发上限
     * @param refillPerSecond   每秒补充的令牌数
     */
    public Decision tryAcquire(String subject, int capacity, double refillPerSecond) {
        if (subject == null || subject.isBlank()) {
            return Decision.failOpen();
        }
        if (capacity <= 0 || refillPerSecond <= 0 || !Double.isFinite(refillPerSecond)) {
            // 注解配错。放行并报 error：让「限流没在跑」这件事在日志里留痕，
            // 而不是变成一个每次请求都返回 429 的接口。
            log.error("限流参数非法，该接口当前不做限流 subject={} capacity={} rate={}",
                    subject, capacity, refillPerSecond);
            return Decision.failOpen();
        }

        try {
            List<?> result = redis.execute(script,
                    List.of(RedisKeys.rateLimitBucket(subject)),
                    String.valueOf(capacity),
                    String.valueOf(refillPerSecond),
                    String.valueOf(System.currentTimeMillis()),
                    "1");
            return interpret(subject, result);
        } catch (RuntimeException ex) {
            log.error("限流 Redis 调用失败，本次放行 subject={}: {}", subject, ex.getMessage());
            return Decision.failOpen();
        }
    }

    /**
     * Lua 的返回是 {@code {allowed, remaining, retryAfterMs}}。
     *
     * 任何一处对不上就放行：脚本返回的形状变了（有人改 Lua 忘了改这边）时，
     * 失败方向必须是「不拦」而不是「全拦」。
     */
    private Decision interpret(String subject, List<?> result) {
        if (result == null || result.size() < 3) {
            log.error("限流脚本返回形状异常，本次放行 subject={} result={}", subject, result);
            return Decision.failOpen();
        }
        long allowed = asLong(result.get(0));
        long remaining = asLong(result.get(1));
        long retryAfterMs = asLong(result.get(2));

        if (allowed == 1) {
            return Decision.allow(remaining);
        }
        // 429 的 Retry-After 是按秒算的，这里向上取整到秒，避免告诉客户端「等 0 秒再试」
        return Decision.deny(retryAfterMs <= 0 ? 1000 : retryAfterMs);
    }

    private static long asLong(Object value) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        if (value instanceof String text) {
            try {
                return Long.parseLong(text);
            } catch (NumberFormatException ex) {
                return -1;
            }
        }
        return -1;
    }
}
