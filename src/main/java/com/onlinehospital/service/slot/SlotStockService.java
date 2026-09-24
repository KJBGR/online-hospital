package com.onlinehospital.service.slot;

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
import java.time.Duration;
import java.util.List;
import java.util.Optional;

/**
 * 号源库存的 Redis 侧。只做「原子增减」，不碰数据库。
 *
 * 这里刻意不吞 Redis 异常：Redis 挂了要能被上层区分出来走兜底，
 * 所以 {@link Outcome#UNAVAILABLE} 与 {@link Outcome#NOT_WARMED} 是两种结果 ——
 * 把「连不上」当成「没预热」会让 Redis 故障被静默降级成 DB 路径，
 * 平时看不见，等到 DB 也扛不住才发现限流层早就没了。
 */
@Service
public class SlotStockService {

    private static final Logger log = LoggerFactory.getLogger(SlotStockService.class);

    /** 库存键的存活时间，比排班日长一截即可，过期后由 DB 重新预热 */
    private static final Duration STOCK_TTL = Duration.ofDays(2);

    public enum Outcome {
        /** 扣减成功 */
        DECREMENTED,
        /** 余量不足 */
        SOLD_OUT,
        /** 键不存在，未预热或已过期 */
        NOT_WARMED,
        /** Redis 连不上 */
        UNAVAILABLE
    }

    public record ReserveResult(Outcome outcome, long remaining) {
        public boolean succeeded() {
            return outcome == Outcome.DECREMENTED;
        }
    }

    private final StringRedisTemplate redis;
    private final RedisScript<Long> reserveScript;
    private final RedisScript<Long> releaseScript;

    public SlotStockService(StringRedisTemplate redis) {
        this.redis = redis;
        this.reserveScript = load("lua/slot_reserve.lua");
        this.releaseScript = load("lua/slot_release.lua");
    }

    /**
     * 把脚本读成字符串再交给 {@link RedisScript#of}，**不要**用
     * {@code DefaultRedisScript.setLocation(Resource)}。
     *
     * <p>后者每次 {@code execute} 都会调一次 {@code getSha1()}，而 Resource 源的
     * {@code getSha1()} 不缓存 —— 每次都重新打开 classpath 文件、读完、再算一遍 SHA1。
     * String 源走的是 {@code StaticScriptSource}，sha1 算一次就留住。
     *
     * <p>2026-09-24 实测（`target/call-path-breakdown.txt`，单线程串行、倒序重跑两轮）：
     *
     * <pre>
     * DefaultRedisScript(ClassPathResource).getSha1()   120.6 / 133.1 µs
     * RedisScript.of(String).getSha1()                    0.1 /   0.1 µs
     * tryReserve：Resource 源 638.0 / 2034.4 µs  vs  String 源 394.0 / 1256.2 µs  → 两轮都是 1.62×
     * </pre>
     *
     * 每一次号源扣减都白烧掉上百微秒去重读一个内容从不变化的文件 ——
     * 而这段代码存在的意义正是扛并发。
     */
    private static RedisScript<Long> load(String classpathLocation) {
        try (InputStream in = new ClassPathResource(classpathLocation).getInputStream()) {
            return RedisScript.of(new String(in.readAllBytes(), StandardCharsets.UTF_8), Long.class);
        } catch (IOException ex) {
            // 读不出来就没有号源扣减，启动时就该炸；拖到第一次抢号才炸会被误读成并发问题
            throw new IllegalStateException("Lua 脚本读不出来：" + classpathLocation, ex);
        }
    }

    /**
     * 用排班当前的真实剩余量预热库存键。
     *
     * setIfAbsent 而不是 set：并发预热时后来者不能把先到者已经扣过的值覆盖回去 ——
     * 覆盖会凭空造出号源，而且没有任何报错。
     */
    public boolean warmUp(Long scheduleId, int remaining, int total) {
        try {
            Boolean created = redis.opsForValue().setIfAbsent(
                    RedisKeys.slotStock(scheduleId), String.valueOf(remaining), STOCK_TTL);
            redis.opsForValue().setIfAbsent(
                    RedisKeys.slotTotal(scheduleId), String.valueOf(total), STOCK_TTL);
            return Boolean.TRUE.equals(created);
        } catch (RuntimeException ex) {
            log.warn("号源预热失败 scheduleId={}: {}", scheduleId, ex.getMessage());
            return false;
        }
    }

    public ReserveResult tryReserve(Long scheduleId, int count) {
        try {
            Long result = redis.execute(reserveScript,
                    List.of(RedisKeys.slotStock(scheduleId)), String.valueOf(count));
            if (result == null) {
                return new ReserveResult(Outcome.UNAVAILABLE, -1);
            }
            if (result == -1L) {
                return new ReserveResult(Outcome.NOT_WARMED, -1);
            }
            if (result == -2L) {
                return new ReserveResult(Outcome.SOLD_OUT, 0);
            }
            return new ReserveResult(Outcome.DECREMENTED, result);
        } catch (RuntimeException ex) {
            log.warn("号源扣减 Redis 失败，将走 DB 兜底 scheduleId={}: {}", scheduleId, ex.getMessage());
            return new ReserveResult(Outcome.UNAVAILABLE, -1);
        }
    }

    /**
     * 归还号源。返回 false 表示没还成（键不在或已达上界），调用方应转 DB 路径。
     * 注意这里**不抛异常** —— 回收是后台任务，一次没还成下一轮会再试。
     */
    public boolean release(Long scheduleId, int count) {
        try {
            Long result = redis.execute(releaseScript,
                    List.of(RedisKeys.slotStock(scheduleId), RedisKeys.slotTotal(scheduleId)),
                    String.valueOf(count));
            return result != null && result >= 0;
        } catch (RuntimeException ex) {
            log.warn("号源归还 Redis 失败 scheduleId={}: {}", scheduleId, ex.getMessage());
            return false;
        }
    }

    /**
     * 扣减之后回滚。业务失败（如 DB 写不进去）时必须调它，
     * 否则 Redis 少一个号、DB 没多一条单，号源就这么漏掉了。
     */
    public void compensate(Long scheduleId, int count) {
        try {
            redis.opsForValue().increment(RedisKeys.slotStock(scheduleId), count);
        } catch (RuntimeException ex) {
            // 补偿失败是最难查的一类：状态从此两边不一致，且无人知晓。
            // 用 error 级别 + 明显的措辞，方便日志告警抓。对账任务会兜住。
            log.error("号源补偿失败！Redis 与 DB 可能已不一致 scheduleId={} count={}",
                    scheduleId, count, ex);
        }
    }

    public Optional<Integer> currentStock(Long scheduleId) {
        try {
            String value = redis.opsForValue().get(RedisKeys.slotStock(scheduleId));
            return value == null ? Optional.empty() : Optional.of(Integer.parseInt(value));
        } catch (RuntimeException ex) {
            return Optional.empty();
        }
    }

    /** 清掉库存键，用于强制下次走 DB 重新预热（对账修复时用） */
    public void evict(Long scheduleId) {
        try {
            redis.delete(List.of(RedisKeys.slotStock(scheduleId), RedisKeys.slotTotal(scheduleId)));
        } catch (RuntimeException ex) {
            log.warn("号源键清除失败 scheduleId={}: {}", scheduleId, ex.getMessage());
        }
    }
}
