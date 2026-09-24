package com.onlinehospital.service.slot;

import com.onlinehospital.common.BizException;
import com.onlinehospital.common.ErrorCode;
import com.onlinehospital.config.RedisKeys;
import com.onlinehospital.domain.entity.Appointment;
import com.onlinehospital.domain.entity.Schedule;
import com.onlinehospital.domain.enums.AppointmentStatus;
import com.onlinehospital.repository.AppointmentConflictProbe;
import com.onlinehospital.repository.AppointmentRepository;
import com.onlinehospital.repository.ScheduleRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;

/**
 * 挂号下单。整个系统的并发正确性集中在这个类里。
 *
 * 两条扣减路径，共用同一个不变式「Redis 剩余量 == DB 剩余量」：
 *
 *  1. Redis 主路径：Lua 原子扣减 → DB 扣减 → 两边都减，一致。
 *  2. DB 兜底路径：Redis 未预热或不可用时，只动 DB，Redis 侧下次预热从 DB 取值。
 *
 * 失败补偿是这条链上最容易被忽略、也最容易出事的一环：
 * Redis 已经扣了，DB 事务却回滚了 —— 若不补偿，这个号源就永久消失了。
 * 补偿挂在事务的 afterCompletion 上，而不是 try/catch 里，
 * 这样「事务因为任何原因回滚」都能覆盖到，包括提交阶段的失败。
 */
@Service
public class ReservationService {

    private static final Logger log = LoggerFactory.getLogger(ReservationService.class);
    private static final Duration SEQ_KEY_TTL = Duration.ofDays(2);

    /** 仍占着号源、且会挡住同一患者重复挂号的状态 */
    private static final List<AppointmentStatus> ACTIVE_APPOINTMENT_STATUSES = List.of(
            AppointmentStatus.PENDING_PAYMENT, AppointmentStatus.BOOKED, AppointmentStatus.CONSULTING);

    private final ScheduleRepository scheduleRepository;
    private final AppointmentRepository appointmentRepository;
    private final AppointmentConflictProbe conflictProbe;
    private final SlotStockService slotStockService;
    private final DelayQueueService delayQueueService;
    private final StringRedisTemplate redis;

    public ReservationService(ScheduleRepository scheduleRepository,
                              AppointmentRepository appointmentRepository,
                              AppointmentConflictProbe conflictProbe,
                              SlotStockService slotStockService,
                              DelayQueueService delayQueueService,
                              StringRedisTemplate redis) {
        this.scheduleRepository = scheduleRepository;
        this.appointmentRepository = appointmentRepository;
        this.conflictProbe = conflictProbe;
        this.slotStockService = slotStockService;
        this.delayQueueService = delayQueueService;
        this.redis = redis;
    }

    /**
     * 挂号。返回已落库的挂号单。
     *
     * @param holdFor 未支付状态下号源被占住多久；到期由回收任务释放
     */
    @Transactional
    public Appointment book(Long scheduleId, Long patientId, String idempotencyKey, Duration holdFor) {
        // ---- 第一层去重：幂等键 ----
        Optional<Appointment> existing = appointmentRepository.findByIdempotencyKey(idempotencyKey);
        if (existing.isPresent()) {
            log.debug("幂等命中，直接返回既有挂号单 key={} id={}", idempotencyKey, existing.get().getId());
            return existing.get();
        }

        Schedule schedule = scheduleRepository.findById(scheduleId)
                .orElseThrow(() -> new BizException(ErrorCode.NOT_FOUND, "排班不存在"));

        // ---- 第二层去重：同一患者对同一排班只能有一张未结束的单 ----
        // 这是「防同一个人占多个号」，与幂等键挡的「同一次请求重复提交」是两件事：
        // 客户端换个 key 再点一次，幂等键拦不住，这一层才拦得住。
        boolean alreadyHeld = appointmentRepository.existsByScheduleIdAndPatientIdAndStatusIn(
                scheduleId, patientId, ACTIVE_APPOINTMENT_STATUSES);
        if (alreadyHeld) {
            throw new BizException(ErrorCode.DUPLICATE_APPOINTMENT, "您已预约该号源，请勿重复挂号");
        }

        boolean redisDeducted = deductViaRedis(schedule);
        if (!redisDeducted) {
            deductViaDatabase(schedule);
        }

        // 截到毫秒：expires_at 的列是 DATETIME(3)，而 LocalDateTime.now() 带纳秒。
        // 不截的话「创建响应里返回的到期时间」与「库里真正存下来的那个」不是同一个值
        // （MySQL 会把 .0948936 四舍五入成 .095），而客户端就是照着响应里的这个值倒计时的。
        LocalDateTime now = LocalDateTime.now().truncatedTo(ChronoUnit.MILLIS);
        Appointment appointment = new Appointment();
        appointment.setScheduleId(scheduleId);
        appointment.setPatientId(patientId);
        appointment.setDoctorId(schedule.getDoctorId());
        appointment.setStatus(AppointmentStatus.PENDING_PAYMENT);
        appointment.setIdempotencyKey(idempotencyKey);
        appointment.setExpiresAt(now.plus(holdFor));
        appointment.setSeqNo(allocateSeqNo(scheduleId));

        Appointment saved = saveWithDuplicateGuard(appointment, idempotencyKey);
        scheduleDelayRecycle(saved.getId(), saved.getExpiresAt());
        return saved;
    }

    /**
     * Redis 主路径。返回 true 表示号源已从 Redis 扣掉，调用方必须保证
     * 「要么事务提交，要么触发补偿」。
     */
    private boolean deductViaRedis(Schedule schedule) {
        SlotStockService.ReserveResult result = slotStockService.tryReserve(schedule.getId(), 1);

        if (result.outcome() == SlotStockService.Outcome.NOT_WARMED) {
            // 冷启动或键过期：用 DB 的真实值预热，然后重试一次。
            // 只重试一次 —— 再失败说明有别的问题，继续重试只是拖长响应时间。
            slotStockService.warmUp(schedule.getId(), schedule.getRemainingSlots(), schedule.getTotalSlots());
            result = slotStockService.tryReserve(schedule.getId(), 1);
        }

        switch (result.outcome()) {
            case DECREMENTED -> {
                registerRollbackCompensation(schedule.getId(), 1);
                deductViaDatabase(schedule);
                return true;
            }
            case SOLD_OUT -> throw new BizException(ErrorCode.SLOT_SOLD_OUT);
            case NOT_WARMED, UNAVAILABLE -> {
                log.warn("号源扣减降级到 DB 路径 scheduleId={} 原因={}", schedule.getId(), result.outcome());
                return false;
            }
        }
        return false;
    }

    /**
     * DB 兜底路径。扣减写成一条带 remaining_slots > 0 的 UPDATE，
     * 受影响行数为 0 即售罄 —— 绝不能「先查剩余量再决定」。
     */
    private void deductViaDatabase(Schedule schedule) {
        int affected = scheduleRepository.tryConsumeSlot(schedule.getId());
        if (affected == 0) {
            throw new BizException(ErrorCode.SLOT_SOLD_OUT);
        }
    }

    /**
     * Redis 扣了、事务却回滚时把号源还回去。
     *
     * 挂在 afterCompletion 而不是 try/catch：事务可能在提交阶段失败，
     * 也可能被外层切面标记回滚，那些路径进不了本方法的 catch 块。
     */
    private void registerRollbackCompensation(Long scheduleId, int count) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            // 没有事务就没有「回滚」的概念，扣了就是扣了
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
                if (status != TransactionSynchronization.STATUS_COMMITTED) {
                    log.warn("事务回滚，补偿 Redis 号源 scheduleId={} count={}", scheduleId, count);
                    slotStockService.compensate(scheduleId, count);
                }
            }
        });
    }

    /**
     * 事务提交后才投递延迟队列。
     *
     * 若在事务里投递，回收任务可能先于提交读到这条 id，
     * 查不到对应的行 —— 它会把「查不到」当成数据问题，而不是「还没提交」。
     */
    private void scheduleDelayRecycle(Long appointmentId, LocalDateTime expiresAt) {
        Instant dueAt = expiresAt.atZone(ZoneId.systemDefault()).toInstant();
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            delayQueueService.schedule(appointmentId, dueAt);
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                delayQueueService.schedule(appointmentId, dueAt);
            }
        });
    }

    /**
     * 分配排班内序号。
     *
     * 首选 Redis INCR（原子、无冲突）。Redis 不可用时退回 max+1 ——
     * 这条退路在并发下会撞号，所以它不是「等价替代」，而是「有唯一索引兜底的降级」。
     * <b>兜底方式是「这次请求失败」，不是「偷偷重试」</b>：撞了 {@code uk_appt_schedule_seq}
     * 会一路抛成 500（{@link #saveWithDuplicateGuard} 里那个探针查不到占号单，于是原样往上抛）。
     * 这里没有重试循环 —— 早先的注释写着「重试到上限才失败」，代码里从来没有过，已按代码改正。
     * 别把这段读成可靠的分号器。
     */
    private int allocateSeqNo(Long scheduleId) {
        try {
            Long seq = redis.opsForValue().increment(RedisKeys.slotSeq(scheduleId));
            if (seq != null) {
                redis.expire(RedisKeys.slotSeq(scheduleId), SEQ_KEY_TTL);
                return seq.intValue();
            }
        } catch (RuntimeException ex) {
            log.warn("序号分配 Redis 失败，退回 DB max+1 scheduleId={}: {}", scheduleId, ex.getMessage());
        }
        return appointmentRepository.maxSeqNo(scheduleId) + 1;
    }

    /**
     * 保存，并把「撞了占号唯一键」翻译成业务语义。
     *
     * 并发下两个请求会同时通过前面两层判断（都是先查后插，串行下成立、并发下两个都查到「没有」），
     * 最终只能有一个写进去，另一个撞唯一键。那不是错误，是对手的请求赢了 ——
     * 但对使用者而言，「你别重复点」必须答成 409，答成 500 前端只会显示「稍后重试」。
     *
     * 两个索引会走到这里：
     *   {@code uk_appt_active_patient} 同一患者并发抢号 —— 本来就要拦的，探针查得到赢家
     *   {@code uk_appt_idempotency}    同一个 key 的同时重复提交 —— 同一个 key 必然是同一个患者，
     *                                  探针查到的就是赢家，于是也答 409
     * 后一种**拿不到**「返回赢家那一单（200）」：那要重新读实体，而此刻 Session 已经不能再用了
     * （见 {@link com.onlinehospital.repository.AppointmentConflictProbe} 的第一条）。
     * 语义上没有损失（「您已预约该号源」对重复提交本来就是实话），而且客户端重试会走
     * {@link #book} 开头那次早检查拿到 200 —— 只有「两份同时在路上」这一种形状会看到 409。
     * **这是取舍，不是漏判，别照着「应该返回赢家」去改。**
     *
     * {@code uk_appt_schedule_seq} 也落到最后那个 {@code throw ex}：序号器降级到 max+1 时
     * 撞号是**真故障**（有 Redis INCR 还撞，说明降级路径在并发下漏了），
     * 保持 500 让它响，别用 409 盖掉。
     */
    private Appointment saveWithDuplicateGuard(Appointment appointment, String idempotencyKey) {
        try {
            return appointmentRepository.saveAndFlush(appointment);
        } catch (DataIntegrityViolationException ex) {
            Optional<Long> winnerId = conflictProbe.findActiveAppointmentId(
                    appointment.getScheduleId(), appointment.getPatientId(), ACTIVE_APPOINTMENT_STATUSES);
            if (winnerId.isPresent()) {
                log.warn("并发挂号撞唯一键，该患者在此排班已有占号单 scheduleId={} patientId={} 既有单id={} key={}",
                        appointment.getScheduleId(), appointment.getPatientId(), winnerId.get(), idempotencyKey);
                throw new BizException(ErrorCode.DUPLICATE_APPOINTMENT, "您已预约该号源，请勿重复挂号");
            }
            log.error("挂号落库撞唯一键，但探针查不到该患者的占号单 —— 不是占号冲突，往下抛 scheduleId={} key={}",
                    appointment.getScheduleId(), idempotencyKey, ex);
            throw ex;
        }
    }
}
