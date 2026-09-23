package com.onlinehospital.job;

import com.onlinehospital.service.slot.AppointmentRecycleService;
import com.xxl.job.core.context.XxlJobHelper;
import com.xxl.job.core.handler.annotation.XxlJob;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 号源回收的两个调度入口。
 *
 * 这个类刻意只做「把调度中心的上下文翻译成参数、把结果翻译成成败」，
 * 一行业务判断都不放 —— 原因是 {@code XxlJobHelper} 全是读 ThreadLocal 的静态方法，
 * 逻辑写在这里就没法脱离调度中心单测了。真正的逻辑在
 * {@link AppointmentRecycleService#drainDelayQueue} 与
 * {@link AppointmentRecycleService#sweepExpired}，它们只收普通参数。
 *
 * <b>两个 handler 都必须把「有失败」上报成 handleFail</b>：
 * 不上报的话调度中心的调度日志是全绿的，而实际上一张单都没回收成功 ——
 * 这类「任务成功但什么都没做」是定时任务里最难发现的一种故障。
 */
@Component
public class AppointmentRecycleJob {

    private static final Logger log = LoggerFactory.getLogger(AppointmentRecycleJob.class);

    private final AppointmentRecycleService recycleService;
    private final int batchSize;

    public AppointmentRecycleJob(AppointmentRecycleService recycleService,
                                 @Value("${app.registration.recycle.batch-size:200}") int batchSize) {
        this.recycleService = recycleService;
        this.batchSize = batchSize;
    }

    /**
     * 排出延迟队列里到期的挂号单。
     *
     * 路由策略应当选**分片广播**：让每个实例都跑，撞上同一批 id 时靠 ZREM 认领互斥。
     * 若选「第一个」，队列就成了单点 —— 那个实例不在线时这条路径整个停摆
     * （虽然分片扫描会兜住，但精确回收退化成分钟级）。
     */
    @XxlJob("appointmentDelayQueueDrainHandler")
    public void drainDelayQueue() {
        try {
            AppointmentRecycleService.RecycleReport report = recycleService.drainDelayQueue(batchSize);
            log.info("延迟队列回收完成 {}", report.summary());
            XxlJobHelper.log(report.summary());
            if (report.failed() > 0) {
                XxlJobHelper.handleFail("部分单回收失败，详见执行日志：" + report.summary());
            } else {
                XxlJobHelper.handleSuccess(report.summary());
            }
        } catch (Exception ex) {
            // 整个任务抛出去（比如 Redis 连不上）—— 必须让调度中心看到失败，
            // 而不是「跑完了、日志是空的、状态是成功的」。
            log.error("延迟队列回收任务异常", ex);
            XxlJobHelper.log("延迟队列回收任务异常: {}", ex.getMessage());
            XxlJobHelper.handleFail(ex.getMessage());
        }
    }

    /**
     * 分片扫描超时未支付的挂号单（最终兜底）。
     *
     * 路由策略应当选**分片广播**：调度中心把 shardIndex / shardTotal 下发给每个实例，
     * 各实例扫 {@code MOD(id, shardTotal) = shardIndex} 那一段，互不相交。
     * 若选「第一个」，分片数恒为 1，一个实例扫全表，兜底能力还在但失去水平扩展。
     */
    @XxlJob("appointmentRecycleSweepHandler")
    public void sweepExpired() {
        int shardIndex = XxlJobHelper.getShardIndex();
        int shardTotal = XxlJobHelper.getShardTotal();
        try {
            AppointmentRecycleService.RecycleReport report =
                    recycleService.sweepExpired(shardIndex, shardTotal, batchSize);
            log.info("分片扫描回收完成 {}", report.summary());
            XxlJobHelper.log(report.summary());
            if (report.failed() > 0) {
                XxlJobHelper.handleFail("部分单回收失败，详见执行日志：" + report.summary());
            } else {
                XxlJobHelper.handleSuccess(report.summary());
            }
        } catch (Exception ex) {
            log.error("分片扫描回收任务异常 shard={}/{}", shardIndex, shardTotal, ex);
            XxlJobHelper.log("分片扫描回收任务异常: {}", ex.getMessage());
            XxlJobHelper.handleFail(ex.getMessage());
        }
    }
}
