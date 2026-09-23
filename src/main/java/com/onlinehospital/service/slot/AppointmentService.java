package com.onlinehospital.service.slot;

import com.onlinehospital.common.BizException;
import com.onlinehospital.common.ErrorCode;
import com.onlinehospital.config.RedisKeys;
import com.onlinehospital.domain.entity.Appointment;
import com.onlinehospital.domain.enums.AppointmentStatus;
import com.onlinehospital.repository.AppointmentRepository;
import com.onlinehospital.security.CurrentUser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 挂号单的读写入口。并发正确性不在这个类里，在 {@link ReservationService} 与
 * {@link AppointmentExpiryService}；这里只做三件事：归属校验、状态判定、把配置读成参数。
 *
 * <b>归属校验一律报 404，不报 403。</b>
 * 403 的含义是「这个 id 存在，只是不属于你」—— 那本身就是一条 id 枚举通道：
 * 攻击者拿 403/404 的差别就能把全库的挂号单 id 扫出来，再配合时间戳推断业务量。
 * 404 对「不存在」和「不是你的」给出完全一样的响应，扫不出任何东西。
 */
@Service
public class AppointmentService {

    private static final Logger log = LoggerFactory.getLogger(AppointmentService.class);

    private final ReservationService reservationService;
    private final AppointmentExpiryService expiryService;
    private final AppointmentRepository appointmentRepository;
    private final DelayQueueService delayQueueService;
    private final StringRedisTemplate redis;
    private final Duration holdFor;

    public AppointmentService(ReservationService reservationService,
                              AppointmentExpiryService expiryService,
                              AppointmentRepository appointmentRepository,
                              DelayQueueService delayQueueService,
                              StringRedisTemplate redis,
                              // 这个键此前零读者：号源被占住多久由调用方随手传，
                              // 于是配置里写的 15 分钟与实际行为无关。接到这里之后它才有意义。
                              @Value("${app.registration.timeout-minutes:15}") long timeoutMinutes) {
        this.reservationService = reservationService;
        this.expiryService = expiryService;
        this.appointmentRepository = appointmentRepository;
        this.delayQueueService = delayQueueService;
        this.redis = redis;
        this.holdFor = Duration.ofMinutes(timeoutMinutes);
    }

    /**
     * 挂号。
     *
     * 幂等键由调用方给（HTTP 头 Idempotency-Key）。除了 {@link ReservationService} 里那两层
     * （DB 唯一键 + 「同一患者同一排班只能有一张未结束的单」），这里加一层
     * <b>Redis SETNX</b>：它挡的是「同一个请求正在处理中，客户端又发了一遍」——
     * 那种情况下 DB 里还没有行，唯一键拦不住，两次请求会双双去扣号源。
     *
     * SETNX 是**快路径而不是正确性保证**：它可能在 Redis 重启/主从切换时失效，
     * 真正兜底的仍然是 DB 唯一键。所以拿不到锁时报 409 而不是静默返回一个假结果。
     */
    public Appointment book(Long scheduleId, Long patientId, String idempotencyKey) {
        String key = idempotencyKey == null || idempotencyKey.isBlank()
                ? null
                : RedisKeys.appointmentIdem(idempotencyKey);

        if (key == null) {
            // 没有幂等键就没有这层保护。不报错 —— 挂号本身是合法的，
            // 只是这条请求重复提交时会被 ReservationService 的第二层去重挡住。
            log.debug("挂号请求未带 Idempotency-Key，跳过 SETNX 层 patientId={}", patientId);
            return reservationService.book(scheduleId, patientId,
                    "auto-" + patientId + "-" + System.nanoTime(), holdFor);
        }

        Boolean acquired = redis.opsForValue().setIfAbsent(key, "1", holdFor);
        if (!Boolean.TRUE.equals(acquired)) {
            // 两种可能：上一次同键请求还在跑，或者它已经成功了。分不清也无所谓 ——
            // 两者对客户端的含义相同：稍后重试同一个键就能拿到那一单。
            throw new BizException(ErrorCode.CONFLICT, "该请求正在处理中，请勿重复提交");
        }

        try {
            return reservationService.book(scheduleId, patientId, idempotencyKey, holdFor);
        } catch (RuntimeException ex) {
            // 失败就必须把占位删掉，否则这个键会在 holdFor 内一直挡着，
            // 客户端重试同一个键（最自然的反应）会被自己的失败请求锁在门外。
            releaseQuietly(key);
            throw ex;
        }
    }

    /**
     * 付款。
     *
     * 重复付款**返回成功**而不是 409：付款这个动作天然幂等，客户端没收到响应就重发是常态，
     * 对它报错会诱使前端弹一个没有意义的错误框。而 CANCELLED / EXPIRED 上的付款
     * 必须拒 —— 那两种状态下号源已经还回去了，放行等于凭空卖出一个不存在的号。
     */
    @Transactional
    public Appointment pay(Long appointmentId, Long patientId) {
        Appointment appointment = require(appointmentId, patientId);
        AppointmentStatus current = appointment.getStatus();

        if (current == AppointmentStatus.BOOKED) {
            return appointment;
        }
        if (current != AppointmentStatus.PENDING_PAYMENT) {
            throw new BizException(ErrorCode.ILLEGAL_STATE_TRANSITION,
                    String.format("挂号单当前为 %s，不能付款", current));
        }

        int affected = appointmentRepository.compareAndSetStatus(
                appointmentId, AppointmentStatus.PENDING_PAYMENT, AppointmentStatus.BOOKED);
        if (affected == 0) {
            // 并发付款，或刚好被回收任务判成超时。都不该再往下走。
            throw new BizException(ErrorCode.CONCURRENT_MODIFICATION, "挂号单状态已变化，请刷新后重试");
        }

        // 已付款的单不该再被延迟队列回收。不摘的话它会到点被取出、CAS 打空、记一条 skipped ——
        // 结果没错，但每天几千条无意义的 skipped 会把真正需要关注的那几条淹掉。
        afterCommit(() -> delayQueueService.cancel(appointmentId));

        log.info("挂号单已支付 appointmentId={} patientId={}", appointmentId, patientId);
        return appointmentRepository.findById(appointmentId)
                .orElseThrow(() -> new BizException(ErrorCode.NOT_FOUND, "挂号单不存在"));
    }

    /** 取消。号源经由 {@link AppointmentExpiryService#cancel} 归还。 */
    public Appointment cancel(Long appointmentId, Long patientId) {
        Appointment appointment = require(appointmentId, patientId);
        AppointmentStatus current = appointment.getStatus();

        if (current == AppointmentStatus.CANCELLED) {
            return appointment;   // 幂等，理由同 pay
        }
        if (!expiryService.cancel(appointmentId, current)) {
            throw new BizException(ErrorCode.CONCURRENT_MODIFICATION, "挂号单状态已变化，请刷新后重试");
        }

        log.info("挂号单已取消 appointmentId={} patientId={} 原状态={}", appointmentId, patientId, current);
        return appointmentRepository.findById(appointmentId)
                .orElseThrow(() -> new BizException(ErrorCode.NOT_FOUND, "挂号单不存在"));
    }

    public List<Appointment> mine(Long patientId) {
        return appointmentRepository.findByPatientIdOrderByCreatedAtDesc(patientId);
    }

    public Appointment require(Long appointmentId, Long patientId) {
        Appointment appointment = appointmentRepository.findById(appointmentId)
                .orElseThrow(() -> new BizException(ErrorCode.NOT_FOUND, "挂号单不存在"));
        if (!appointment.getPatientId().equals(patientId)) {
            throw new BizException(ErrorCode.NOT_FOUND, "挂号单不存在");
        }
        return appointment;
    }

    /**
     * 读单张挂号单。患者只能看自己的，院内工作人员可以看全部。
     *
     * 「工作人员看全部」是有意的：医生要核对这次问诊挂的是不是他那个号，
     * 管理员要处理纠纷。而把可见范围收紧到「只有接诊医生」会让医生在接诊**之前**看不到单子 ——
     * 那时问诊还没建立，他手上只有 appointmentId。
     */
    public Appointment requireVisible(Long appointmentId, CurrentUser actor) {
        if (actor == null) {
            throw new BizException(ErrorCode.UNAUTHORIZED);
        }
        if (actor.role().isStaff()) {
            return appointmentRepository.findById(appointmentId)
                    .orElseThrow(() -> new BizException(ErrorCode.NOT_FOUND, "挂号单不存在"));
        }
        return require(appointmentId, actor.userId());
    }

    /**
     * 号源是否还占着。供问诊侧判断「这张单还能不能开问诊」。
     */
    public boolean holdsSlot(Long appointmentId) {
        return appointmentRepository.findById(appointmentId)
                .map(a -> a.getStatus().holdsSlot())
                .orElse(false);
    }

    public LocalDateTime holdDeadline() {
        return LocalDateTime.now().plus(holdFor);
    }

    /** 对外暴露一下，便于测试与文档说明「号源被占住多久」。 */
    public Duration holdFor() {
        return holdFor;
    }

    private void releaseQuietly(String key) {
        try {
            redis.delete(key);
        } catch (RuntimeException ex) {
            // 删不掉不能盖住真正的失败原因：占位键最坏会在 holdFor 后自然过期。
            log.warn("幂等占位键清理失败 key={}: {}", key, ex.getMessage());
        }
    }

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
