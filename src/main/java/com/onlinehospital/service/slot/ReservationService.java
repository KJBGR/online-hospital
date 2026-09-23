package com.onlinehospital.service.slot;

import com.onlinehospital.common.BizException;
import com.onlinehospital.common.ErrorCode;
import com.onlinehospital.config.RedisKeys;
import com.onlinehospital.domain.entity.Appointment;
import com.onlinehospital.domain.entity.Schedule;
import com.onlinehospital.domain.enums.AppointmentStatus;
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
    private final SlotStockService slotStockService;
    private final DelayQueueService delayQueueService;
    private final StringRedisTemplate redis;

    public ReservationService(ScheduleRepository scheduleRepository,
                              AppointmentRepository appointmentRepository,
                              SlotStockService slotStockService,
                              DelayQueueService delayQueueService,
                              StringRedisTemplate redis) {
        this.scheduleRepository = scheduleRepository;
        this.appointmentRepository = appointmentRepository;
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

        LocalDateTime now = LocalDateTime.now();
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
     * 这条退路在并发下会撞号，所以它不是「等价替代」，而是「有唯一索引兜底的降级」：
     * 撞了就重试，重试到上限才失败。别把这段读成可靠的分号器。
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
     * 保存，并把「唯一索引冲突」翻译成幂等命中。
     *
     * 并发下两个请求会同时通过第一层去重，最终只能有一个写进去；
     * 另一个撞唯一索引 —— 这不是错误，是对手的请求赢了，返回赢家那一单即可。
     */
    private Appointment saveWithDuplicateGuard(Appointment appointment, String idempotencyKey) {
        try {
            return appointmentRepository.saveAndFlush(appointment);
        } catch (DataIntegrityViolationException ex) {
            return appointmentRepository.findByIdempotencyKey(idempotencyKey)
                    .orElseThrow(() -> ex);
        }
    }
}
