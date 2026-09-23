package com.onlinehospital.service.slot;

import com.onlinehospital.config.RedisKeys;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * 基于 ZSET 的延迟队列：待回收的挂号单按到期时间排序。
 *
 * 为什么不用 Kafka 的延迟 topic：Kafka 没有原生的定时投递，
 * 常见做法是「延时 topic 层层转发」或单分区 + 时间戳过滤，
 * 前者要维护多层 topic，后者会把消费位点卡在队首。
 * 这里仅需要「到点取出」，ZSET 的 score 就是到期时间，一次 ZRANGEBYSCORE 搞定。
 *
 * **认领语义**：取出 ≠ 认领成功。ZREM 返回 1 才是真正抢到，
 * 多实例并发轮询时靠它互斥，不需要额外加锁。
 */
@Service
public class DelayQueueService {

    private static final Logger log = LoggerFactory.getLogger(DelayQueueService.class);

    private final StringRedisTemplate redis;

    public DelayQueueService(StringRedisTemplate redis) {
        this.redis = redis;
    }

    public void schedule(Long appointmentId, Instant dueAt) {
        redis.opsForZSet().add(RedisKeys.appointmentDelayQueue(),
                String.valueOf(appointmentId), dueAt.toEpochMilli());
    }

    /** 取消待回收（用户主动支付/取消时调用），返回是否真的移除了 */
    public boolean cancel(Long appointmentId) {
        Long removed = redis.opsForZSet().remove(RedisKeys.appointmentDelayQueue(),
                String.valueOf(appointmentId));
        return removed != null && removed > 0;
    }

    /**
     * 取出到期的候选者，逐个 ZREM 认领。
     *
     * 先范围查询再逐条 ZREM，而不是「查出来就当自己的」：
     * 多个实例同时轮询时，两边都会查到同一批 id，
     * 但 ZREM 只有一个能拿到 1。
     */
    public List<Long> pollDue(int batchSize) {
        long now = Instant.now().toEpochMilli();
        Set<String> candidates = redis.opsForZSet().rangeByScore(
                RedisKeys.appointmentDelayQueue(), 0, now, 0, batchSize);
        if (candidates == null || candidates.isEmpty()) {
            return List.of();
        }

        List<Long> claimed = new ArrayList<>(candidates.size());
        for (String candidate : candidates) {
            Long removed = redis.opsForZSet().remove(RedisKeys.appointmentDelayQueue(), candidate);
            if (removed != null && removed > 0) {
                try {
                    claimed.add(Long.valueOf(candidate));
                } catch (NumberFormatException ex) {
                    log.error("延迟队列中存在非法成员，已丢弃: {}", candidate);
                }
            }
        }
        return claimed;
    }

    /** 认领后处理失败要放回去，否则这张单永远不会被回收 */
    public void requeue(Long appointmentId, Instant dueAt) {
        redis.opsForZSet().add(RedisKeys.appointmentDelayQueue(),
                String.valueOf(appointmentId), dueAt.toEpochMilli());
    }

    public long size() {
        Long size = redis.opsForZSet().zCard(RedisKeys.appointmentDelayQueue());
        return size == null ? 0 : size;
    }
}
