package com.onlinehospital.service.slot;

import com.onlinehospital.common.BizException;
import com.onlinehospital.common.ErrorCode;
import com.onlinehospital.domain.entity.Appointment;
import com.onlinehospital.domain.enums.AppointmentStatus;
import com.onlinehospital.repository.AppointmentRepository;
import com.onlinehospital.repository.ScheduleRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * 「把一张挂号单终结掉，并把号源还回去」这一个事务单元。两条入口共用它：
 *
 *  1. {@link #expire} —— 超时未支付的单，由回收任务驱动（延迟队列 / 分片扫描）
 *  2. {@link #cancel} —— 用户主动取消，由接口驱动
 *
 * 两者只差 expected / next 两个状态，其余三件事完全相同：CAS 抢所有权、归还 DB 号源、
 * 提交后释放 Redis 并把 id 从延迟队列里摘掉。抄一份出来迟早会漂 ——
 * 漏掉 afterCommit 那两件事的症状是「Redis 里号少了，但没有任何报错」。
 *
 * <b>为什么单独成类，而不是把方法放进 AppointmentRecycleService</b>：
 * 那个类需要批量逐条调用它，而 Spring 的事务是**代理**实现的 ——
 * 同一个类内部自调用不经过代理，{@code @Transactional} 会被静默忽略。
 * 这里的后果不是「少一层事务」那么轻：{@code compareAndSetStatus} 是
 * {@code @Modifying} 批量更新，没有活动事务时 Hibernate 直接抛
 * {@code TransactionRequiredException}，回收链整条失效。
 *
 * 而这个失败在单测里特别容易被漏掉 —— 直接 new 出对象来测的话本来就没有代理，
 * 有没有 @Transactional 表现完全一样。所以它必须跨 bean 调用，
 * 且 {@code AppointmentRecycleServiceTest} 要断言「调用的是注入进来的这个 bean」。
 *
 * 事务边界划在「CAS + DB 归还」上，Redis 侧的动作挂到提交之后 ——
 * 事务一旦回滚，Redis 那两处一步都没动过，不需要补偿逻辑。
 * 补偿是这条链上最容易写错的一环（见 {@code ReservationService} 里那段），能绕开就绕开。
 *
 * （类名里的 Expiry 现在比它的职责窄：它还管取消。重命名要动 Job、RecycleService 与它们的测试，
 * 收益只是名字好看一点，所以先留着。）
 */
@Service
public class AppointmentExpiryService {

    private static final Logger log = LoggerFactory.getLogger(AppointmentExpiryService.class);

    private final AppointmentRepository appointmentRepository;
    private final ScheduleRepository scheduleRepository;
    private final SlotStockService slotStockService;
    private final DelayQueueService delayQueueService;

    public AppointmentExpiryService(AppointmentRepository appointmentRepository,
                                    ScheduleRepository scheduleRepository,
                                    SlotStockService slotStockService,
                                    DelayQueueService delayQueueService) {
        this.appointmentRepository = appointmentRepository;
        this.scheduleRepository = scheduleRepository;
        this.slotStockService = slotStockService;
        this.delayQueueService = delayQueueService;
    }

    /**
     * 待支付 → 已过期，归还号源。
     *
     * 必须由**外部**调用（走代理），类内自调用会丢掉事务。
     */
    @Transactional
    public RecycleOutcome expire(Long appointmentId) {
        Appointment appointment = appointmentRepository.findById(appointmentId).orElse(null);
        if (appointment == null) {
            // 扫描路径是从库里查出来的，查不到说明有人绕过应用删了数据。值得 error。
            log.error("待回收的挂号单不存在 appointmentId={}", appointmentId);
            return RecycleOutcome.NOT_FOUND;
        }

        // ---- 所有权令牌。返回 1 才意味着本次由我回收 ----
        int affected = appointmentRepository.compareAndSetStatus(
                appointmentId, AppointmentStatus.PENDING_PAYMENT, AppointmentStatus.EXPIRED);
        if (affected == 0) {
            // 已付款、已取消，或另一条路径刚刚回收完。三种都不该动号源。
            // 这是正常结局，不是异常 —— 延迟队列和分片扫描本来就会扫到同一张单。
            log.debug("回收跳过，状态已不是 PENDING_PAYMENT appointmentId={}", appointmentId);
            return RecycleOutcome.SKIPPED;
        }

        releaseHeldSlot(appointment.getScheduleId(), appointmentId);
        return RecycleOutcome.RECYCLED;
    }

    /**
     * 用户主动取消。
     *
     * @param expected 调用方读到的当前状态。**由调用方传进来而不是在这里重新读**：
     *                 归属校验与「这个状态能不能取消」的判定都在调用方（它必须读一次单子才能判），
     *                 本方法只负责改。CAS 拿这个值当条件，读错了或读旧了都只会退化成 0 行，
     *                 不会改错单。
     * @return true 表示本次由我取消并归还了号源；false 表示状态已被别人改过
     */
    @Transactional
    public boolean cancel(Long appointmentId, AppointmentStatus expected) {
        if (expected != AppointmentStatus.PENDING_PAYMENT && expected != AppointmentStatus.BOOKED) {
            // 到 CONSULTING 就已经进问诊了，那之后要走问诊的取消，不能再从挂号单这一侧动号源。
            throw new BizException(ErrorCode.ILLEGAL_STATE_TRANSITION,
                    String.format("挂号单当前为 %s，不能取消", expected));
        }

        Appointment appointment = appointmentRepository.findById(appointmentId)
                .orElseThrow(() -> new BizException(ErrorCode.NOT_FOUND, "挂号单不存在"));

        int affected = appointmentRepository.compareAndSetStatus(
                appointmentId, expected, AppointmentStatus.CANCELLED);
        if (affected == 0) {
            log.debug("取消失败，状态已不是 {} appointmentId={}", expected, appointmentId);
            return false;
        }

        releaseHeldSlot(appointment.getScheduleId(), appointmentId);
        return true;
    }

    /**
     * CAS 赢了之后必须做的三件事，一条都不能少。
     *
     * 抽出来的唯一理由是「少做一件不会报错」：漏了 DB 归还，号源就永久少一个；
     * 漏了 Redis 归还，Redis 与 DB 从此对不上账，而两边各自看都正常。
     */
    private void releaseHeldSlot(Long scheduleId, Long appointmentId) {
        // ---- 归还排班号源（DB 是真相） ----
        int released = scheduleRepository.releaseSlot(scheduleId);
        if (released == 0) {
            // CAS 赢了却还不了号，说明 remaining_slots 已经等于 total_slots：
            // 这个排班的号已经被还满了。属于数据问题而不是并发问题，
            // 所以是 error —— 它意味着「已售出」与「剩余」已经对不上账。
            log.error("号源归还被上界挡住，排班剩余量已达总量 scheduleId={} appointmentId={}",
                    scheduleId, appointmentId);
        }

        afterCommit(() -> {
            // Redis 归还失败不致命：DB 已是对的，库存键会在预热或过期后从 DB 重建。
            // 反过来（Redis 还了而事务回滚）才会把号越还越多，而提交后才执行排除了那种可能。
            slotStockService.release(scheduleId, 1);
            // 队列里可能已经没有这条了（延迟队列路径进来时刚 ZREM 掉），返回 false 属正常。
            delayQueueService.cancel(appointmentId);
        });
    }

    /** 把动作推迟到事务提交之后；没有活动事务时立即执行（单测直接调用会走这条）。 */
    private void afterCommit(Runnable action) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            action.run();
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                action.run();
            }
        });
    }
}
