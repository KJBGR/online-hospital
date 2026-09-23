package com.onlinehospital.service.ratelimit;

import com.onlinehospital.config.RedisKeys;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 令牌桶的算术验证：**真 Redis、真 Lua**。
 *
 * 这个类不能被杀掉换成 mock。限流器里唯一有含量的东西就是那段脚本 ——
 * 它是「读令牌 → 按时间补 → 判断 → 写回」四步的原子化。用一个返回预设值的假脚本
 * 去替它，测的就是自己写的那几行 if，而不是真正会跑在线上、决定请求放不放行的那段代码。
 *
 * 因此这里不启 Spring 上下文（那要 MySQL），只连 Redis。没有 Redis 时整个类跳过。
 */
@EnabledIf("redisReachable")
class TokenBucketRateLimiterRedisTest {

    private static final String HOST = env("REDIS_HOST", "localhost");
    private static final int PORT = Integer.parseInt(env("REDIS_PORT", "16379"));

    private static LettuceConnectionFactory factory;
    private static StringRedisTemplate redis;
    private static TokenBucketRateLimiter limiter;

    /** 每个用例用自己的 subject，避免相互干扰，也便于结尾整批清理。 */
    private static final String RUN = UUID.randomUUID().toString().substring(0, 8);

    static boolean redisReachable() {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(HOST, PORT), 300);
            return true;
        } catch (IOException ex) {
            System.err.printf("跳过令牌桶集成测试：Redis %s:%d 连不上%n", HOST, PORT);
            return false;
        }
    }

    private static String env(String key, String fallback) {
        String value = System.getenv(key);
        return value == null || value.isBlank() ? fallback : value;
    }

    @BeforeAll
    static void connect() {
        factory = new LettuceConnectionFactory(HOST, PORT);
        factory.afterPropertiesSet();
        redis = new StringRedisTemplate(factory);
        redis.afterPropertiesSet();
        limiter = new TokenBucketRateLimiter(redis);
    }

    @AfterAll
    static void disconnect() {
        if (redis != null) {
            redis.delete(RedisKeys.rateLimitBucket("test:" + RUN + ":*"));
            // 上面那条删不掉通配的键（RedisKeys 只拼单个键名），逐个 subject 再删一次
            for (String subject : subjects()) {
                redis.delete(RedisKeys.rateLimitBucket(subject));
            }
        }
        if (factory != null) {
            factory.destroy();
        }
    }

    private static List<String> subjects() {
        return List.of(
                "test:" + RUN + ":burst",
                "test:" + RUN + ":refill",
                "test:" + RUN + ":iso-a",
                "test:" + RUN + ":iso-b",
                "test:" + RUN + ":ttl",
                "test:" + RUN + ":race");
    }

    private static String subject(String name) {
        return "test:" + RUN + ":" + name;
    }

    @Test
    @DisplayName("突发上限：容量 3 的桶连打 3 次全放行，第 4 次被拒且给出等待时间")
    void allowsBurstThenDenies() {
        String key = subject("burst");
        // 速率取 0.1/s（10 秒一个令牌），保证这个用例的执行窗口里补不进新令牌 ——
        // 否则「第 4 次被拒」会变成一个依赖机器快慢的断言。
        for (int i = 1; i <= 3; i++) {
            TokenBucketRateLimiter.Decision decision = limiter.tryAcquire(key, 3, 0.1);
            assertThat(decision.allowed()).as("第 %d 次应当放行", i).isTrue();
            assertThat(decision.degraded()).as("真 Redis 上不该出现降级").isFalse();
        }

        TokenBucketRateLimiter.Decision denied = limiter.tryAcquire(key, 3, 0.1);
        assertThat(denied.allowed()).isFalse();
        assertThat(denied.retryAfterMs())
                .as("0.1 令牌/秒，还差 1 个令牌 → 约 10 秒")
                .isBetween(9000L, 11000L);
    }

    @Test
    @DisplayName("按时间补充：桶空了之后等够时间就能再拿一个")
    void refillsOverTime() throws Exception {
        String key = subject("refill");
        // 容量 1、速率 2/s → 500ms 一个令牌。
        //
        // 这个速率不能再快：第一次试过 20/s（50ms 一个），结果「紧接着的第二次应当被拒」
        // 变成了一个依赖机器快慢的断言 —— 两次调用之间只要跨过 50ms（一次网络往返 + JIT
        // 就能做到），令牌已经补回来了，测试随机变红。限流测试的时间窗口必须留出
        // 比被测窗口大一个数量级的余量。
        assertThat(limiter.tryAcquire(key, 1, 2).allowed()).isTrue();
        assertThat(limiter.tryAcquire(key, 1, 2).allowed()).as("紧接着的第二次应当被拒").isFalse();

        Thread.sleep(900);

        assertThat(limiter.tryAcquire(key, 1, 2).allowed()).as("等过 900ms 后应当恢复").isTrue();
    }

    @Test
    @DisplayName("桶按 subject 隔离：把 A 打空不影响 B")
    void subjectsAreIsolated() {
        String keyA = subject("iso-a");
        String keyB = subject("iso-b");

        assertThat(limiter.tryAcquire(keyA, 1, 0.1).allowed()).isTrue();
        assertThat(limiter.tryAcquire(keyA, 1, 0.1).allowed()).as("A 已经空了").isFalse();

        assertThat(limiter.tryAcquire(keyB, 1, 0.1).allowed())
                .as("B 是另一个桶，不该受 A 影响 —— 这条挂了通常意味着键里少了用途前缀")
                .isTrue();
    }

    @Test
    @DisplayName("桶键会过期：不能留一个永不过期的键在 Redis 里慢慢堆")
    void bucketKeyExpires() {
        String key = subject("ttl");
        limiter.tryAcquire(key, 10, 5);

        Long ttlSeconds = redis.getExpire(RedisKeys.rateLimitBucket(key), TimeUnit.SECONDS);
        assertThat(ttlSeconds)
                .as("TTL 必须为正：容量 10、速率 5/s → 回满需 2 秒，留 2 倍余量")
                .isNotNull()
                .isPositive();
    }

    @Test
    @DisplayName("并发下不多发令牌：容量 5 的桶被 16 个线程同时抢，恰好 5 个成功")
    void neverOvershootsUnderConcurrency() throws Exception {
        String key = subject("race");
        int capacity = 5;
        int threads = 16;

        // 速率 0.5/s → 2 秒才补一个，整个并发窗口里补不进新令牌
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CyclicBarrier barrier = new CyclicBarrier(threads);
        try {
            List<Callable<Boolean>> tasks = IntStream.range(0, threads)
                    .<Callable<Boolean>>mapToObj(i -> () -> {
                        barrier.await(5, TimeUnit.SECONDS);
                        return limiter.tryAcquire(key, capacity, 0.5).allowed();
                    })
                    .toList();

            List<Future<Boolean>> futures = pool.invokeAll(tasks);
            long allowed = 0;
            for (Future<Boolean> future : futures) {
                if (future.get(10, TimeUnit.SECONDS)) {
                    allowed++;
                }
            }

            // 这条是整段 Lua 存在的唯一理由：四步分开做的话，并发请求会读到同一个旧令牌数，
            // 16 个线程可能全部放行 —— 而且是在负载最高、最需要限流的时刻失效。
            assertThat(allowed).isEqualTo(capacity);
        } finally {
            pool.shutdownNow();
        }
    }
}
