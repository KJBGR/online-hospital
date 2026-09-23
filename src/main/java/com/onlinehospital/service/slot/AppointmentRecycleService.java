package com.onlinehospital.service.slot;

import com.onlinehospital.domain.enums.AppointmentStatus;
import com.onlinehospital.repository.AppointmentRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 挂号单回收的批量编排 —— 决定「这一轮要回收哪些单」，具体怎么回收交给
 * {@link AppointmentExpiryService}。
 *
 * 两条触发路径：
 *
 *  1. <b>延迟队列（精确）</b>：到期那一刻由 ZSET 取出，延迟最低。
 *  2. <b>分片扫描（兜底）</b>：定时扫 DB 里所有超时未支付的单，按 id 取模分片，覆盖全集。
 *
 * 为什么两条都必须有：路径 1 的状态全在 Redis 里，而 Redis 是会丢东西的 ——
 * 实例在 ZREM 之后、回收完成之前崩掉，这条 id 就既不在队列里、也没被回收；
 * 此外还有 Redis 被清、键被淘汰、运维误删。丢了之后如果没有路径 2，
 * 那张单就一直占着号源直到人工发现，而它看起来和正常单没有任何区别。
 * 路径 2 只依赖数据库，是这条链的最终保证。
 *
 * 两条路径必然扫到同一张单，所以「谁来做」不能靠约定，只能靠
 * {@code AppointmentExpiryService} 里的 CAS。这里可以放心重试、放心重叠。
 */
@Service
public class AppointmentRecycleService {

    private static final Logger log = LoggerFactory.getLogger(AppointmentRecycleService.class);

    /** 一批回收的结果，进任务日志 */
    public record RecycleReport(String source, int scanned, int recycled, int skipped, int failed) {
        public String summary() {
            return String.format("%s 扫描=%d 回收=%d 跳过=%d 失败=%d",
                    source, scanned, recycled, skipped, failed);
        }
    }

    private final AppointmentExpiryService expiryService;
    private final AppointmentRepository appointmentRepository;
    private final DelayQueueService delayQueueService;
    private final Duration retryDelay;

    public AppointmentRecycleService(AppointmentExpiryService expiryService,
                                     AppointmentRepository appointmentRepository,
                                     DelayQueueService delayQueueService,
                                     @Value("${app.registration.recycle.retry-delay-seconds:60}") long retryDelaySeconds) {
        this.expiryService = expiryService;
        this.appointmentRepository = appointmentRepository;
        this.delayQueueService = delayQueueService;
        this.retryDelay = Duration.ofSeconds(retryDelaySeconds);
    }

    /** 回收单张单。走注入进来的 bean，事务才在（见 AppointmentExpiryService 的类注释）。 */
    public RecycleOutcome recycleDue(Long appointmentId) {
        return expiryService.expire(appointmentId);
    }

    /**
     * 排出延迟队列里已到期的成员并回收。
     *
     * 这个任务在**每个执行器实例上都会跑**（分片广播），实例之间靠
     * {@link DelayQueueService#pollDue} 的 ZREM 认领语义互斥 ——
     * 那正是它「先范围查询再逐条 ZREM」而不是「查出来就当自己的」的原因。
     */
    public RecycleReport drainDelayQueue(int batchSize) {
        List<Long> claimed = delayQueueService.pollDue(batchSize);
        if (claimed.isEmpty()) {
            return new RecycleReport("delay-queue", 0, 0, 0, 0);
        }
        return recycleAll("delay-queue", claimed, true);
    }

    /**
     * 分片扫描超时未支付的单并回收。
     *
     * {@code MOD(id, shardTotal) = shardIndex} 保证各分片扫到的 id 集合**互不相交**，
     * 合起来是全集 —— 不重不漏由取模本身保证，不依赖任何运行时状态。
     * 这也正是它比延迟队列可靠的原因。
     *
     * @param shardIndex 当前分片序号，由调度中心下发（非广播触发时为 0）
     * @param shardTotal 分片总数（非广播触发时为 1）
     */
    public RecycleReport sweepExpired(int shardIndex, int shardTotal, int batchSize) {
        // 调度中心异常时会下发 0，取模直接除零。按「单分片」处理而不是崩掉整个任务。
        if (shardTotal < 1) {
            log.warn("分片总数为 {}，按单分片处理", shardTotal);
            shardTotal = 1;
            shardIndex = 0;
        }
        String source = "sweep#" + shardIndex + "/" + shardTotal;
        if (shardIndex < 0 || shardIndex >= shardTotal) {
            log.warn("分片序号 {} 超出 [0,{})，本分片不做任何事", shardIndex, shardTotal);
            return new RecycleReport(source, 0, 0, 0, 0);
        }

        List<Long> ids = appointmentRepository.findExpiredIdsByShard(
                AppointmentStatus.PENDING_PAYMENT,
                LocalDateTime.now(),
                shardTotal,
                shardIndex,
                PageRequest.of(0, batchSize));

        return recycleAll(source, ids, false);
    }

    /**
     * 逐条回收，单条失败不拖垮整批。
     *
     * @param requeueOnFailure 失败后是否放回延迟队列。只有延迟队列那条路径该这么做 ——
     *                         它已经把成员从队列里摘掉了，不放回去就只能干等下一轮扫描；
     *                         而扫描路径本来就在按周期跑，同一条单下轮自然会被再扫到，
     *                         再放回队列反而制造出「失败一次就永远每分钟重试」的循环。
     */
    private RecycleReport recycleAll(String source, List<Long> ids, boolean requeueOnFailure) {
        int recycled = 0;
        int skipped = 0;
        int failed = 0;

        for (Long id : ids) {
            try {
                if (expiryService.expire(id) == RecycleOutcome.RECYCLED) {
                    recycled++;
                } else {
                    skipped++;
                }
            } catch (RuntimeException ex) {
                failed++;
                log.error("回收失败 {} appointmentId={}", source, id, ex);
                if (requeueOnFailure) {
                    delayQueueService.requeue(id, Instant.now().plus(retryDelay));
                }
            }
        }
        return new RecycleReport(source, ids.size(), recycled, skipped, failed);
    }
}
