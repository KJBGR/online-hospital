package com.onlinehospital.service.slot;

import com.onlinehospital.common.BizException;
import com.onlinehospital.common.ErrorCode;
import com.onlinehospital.domain.entity.Appointment;
import com.onlinehospital.domain.entity.Schedule;
import com.onlinehospital.domain.enums.AppointmentStatus;
import com.onlinehospital.repository.AppointmentConflictProbe;
import com.onlinehospital.repository.AppointmentRepository;
import com.onlinehospital.repository.ScheduleRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Duration;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 挂号的下单链。这里锁的是几条容易被改坏的性质：
 *   1. Redis 报售罄时绝不去碰 DB（否则兜底路径反而成了超卖入口）
 *   2. Redis 扣了但事务回滚时必须补偿
 *   3. 幂等命中与「同一患者重复挂号」是两件事，各自都要拦
 *   4. 回收任务只在提交之后投递
 */
@ExtendWith(MockitoExtension.class)
class ReservationServiceTest {

    private static final Long SCHEDULE_ID = 100L;
    private static final Long PATIENT_ID = 7L;
    private static final String IDEM_KEY = "idem-abc";
    private static final Long SAVED_ID = 999L;

    @Mock
    private ScheduleRepository scheduleRepository;
    @Mock
    private AppointmentRepository appointmentRepository;
    @Mock
    private AppointmentConflictProbe conflictProbe;
    @Mock
    private SlotStockService slotStockService;
    @Mock
    private DelayQueueService delayQueueService;
    @Mock
    private StringRedisTemplate redis;
    @Mock
    private ValueOperations<String, String> valueOps;

    private ReservationService service;

    @BeforeEach
    void setUp() {
        service = new ReservationService(scheduleRepository, appointmentRepository, conflictProbe,
                slotStockService, delayQueueService, redis);
    }

    @AfterEach
    void tearDown() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    @DisplayName("Redis 主路径：两处扣减都成功，落库并在提交后投递回收")
    void redisPathHappyCase() {
        givenSchedule(10);
        givenNoDuplicate();
        givenReserve(SlotStockService.Outcome.DECREMENTED, 9);
        givenDatabaseDeductionSucceeds();
        givenSeqFromRedis();
        givenSaveAssignsId();

        Appointment result = service.book(SCHEDULE_ID, PATIENT_ID, IDEM_KEY, Duration.ofMinutes(15));

        assertThat(result.getStatus()).isEqualTo(AppointmentStatus.PENDING_PAYMENT);
        assertThat(result.getPatientId()).isEqualTo(PATIENT_ID);
        assertThat(result.getSeqNo()).isEqualTo(1);
        assertThat(result.getExpiresAt()).isNotNull();
        verify(delayQueueService).schedule(eq(SAVED_ID), any());
        verify(slotStockService, never()).compensate(anyLong(), anyInt());
    }

    @Test
    @DisplayName("Redis 报售罄时绝不碰 DB —— 兜底路径不能变成超卖入口")
    void soldOutInRedisNeverTouchesDatabase() {
        givenSchedule(1);
        givenNoDuplicate();
        givenReserve(SlotStockService.Outcome.SOLD_OUT, 0);

        assertThatThrownBy(() -> service.book(SCHEDULE_ID, PATIENT_ID, IDEM_KEY, Duration.ofMinutes(15)))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).errorCode())
                .isEqualTo(ErrorCode.SLOT_SOLD_OUT);

        verify(scheduleRepository, never()).tryConsumeSlot(anyLong());
        verify(appointmentRepository, never()).saveAndFlush(any());
    }

    @Test
    @DisplayName("键未预热：先按 DB 真值预热再重试一次；只重试一次，不无限重试")
    void notWarmedTriggersWarmUpAndSingleRetry() {
        givenSchedule(10);
        givenNoDuplicate();
        givenDatabaseDeductionSucceeds();
        givenSeqFromRedis();
        givenSaveAssignsId();
        when(slotStockService.tryReserve(SCHEDULE_ID, 1))
                .thenReturn(new SlotStockService.ReserveResult(SlotStockService.Outcome.NOT_WARMED, -1))
                .thenReturn(new SlotStockService.ReserveResult(SlotStockService.Outcome.DECREMENTED, 9));

        service.book(SCHEDULE_ID, PATIENT_ID, IDEM_KEY, Duration.ofMinutes(15));

        verify(slotStockService).warmUp(SCHEDULE_ID, 10, 10);
        verify(slotStockService, times(2)).tryReserve(SCHEDULE_ID, 1);
    }

    @Test
    @DisplayName("预热后仍拿不到键：退回 DB 路径，不卡在重试上")
    void stillNotWarmedAfterWarmUpFallsBackToDatabase() {
        givenSchedule(10);
        givenNoDuplicate();
        givenReserve(SlotStockService.Outcome.NOT_WARMED, -1);
        givenDatabaseDeductionSucceeds();
        givenSeqFromRedis();
        givenSaveAssignsId();

        Appointment result = service.book(SCHEDULE_ID, PATIENT_ID, IDEM_KEY, Duration.ofMinutes(15));

        assertThat(result).isNotNull();
        verify(slotStockService, times(2)).tryReserve(SCHEDULE_ID, 1);
        verify(scheduleRepository).tryConsumeSlot(SCHEDULE_ID);
    }

    @Test
    @DisplayName("Redis 连不上：整个流程降级到 DB，仍然能下单")
    void redisUnavailableFallsBackToDatabase() {
        givenSchedule(10);
        givenNoDuplicate();
        givenReserve(SlotStockService.Outcome.UNAVAILABLE, -1);
        givenDatabaseDeductionSucceeds();
        givenSeqFromRedis();
        givenSaveAssignsId();

        Appointment result = service.book(SCHEDULE_ID, PATIENT_ID, IDEM_KEY, Duration.ofMinutes(15));

        assertThat(result).isNotNull();
        // 降级路径下 Redis 没扣过，自然也不该有补偿
        verify(slotStockService, never()).compensate(anyLong(), anyInt());
    }

    @Test
    @DisplayName("DB 兜底发现余量为 0：返回售罄，不是 500")
    void databaseSoldOutReportsSoldOut() {
        givenSchedule(0);
        givenNoDuplicate();
        givenReserve(SlotStockService.Outcome.UNAVAILABLE, -1);
        when(scheduleRepository.tryConsumeSlot(SCHEDULE_ID)).thenReturn(0);

        assertThatThrownBy(() -> service.book(SCHEDULE_ID, PATIENT_ID, IDEM_KEY, Duration.ofMinutes(15)))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).errorCode())
                .isEqualTo(ErrorCode.SLOT_SOLD_OUT);
    }

    @Test
    @DisplayName("Redis 序号分配不可用时退回 DB max+1")
    void seqAllocationFallsBackToDatabase() {
        givenSchedule(10);
        givenNoDuplicate();
        givenReserve(SlotStockService.Outcome.UNAVAILABLE, -1);
        givenDatabaseDeductionSucceeds();
        givenSaveAssignsId();
        when(redis.opsForValue()).thenThrow(new RuntimeException("redis down"));
        when(appointmentRepository.maxSeqNo(SCHEDULE_ID)).thenReturn(41);

        Appointment result = service.book(SCHEDULE_ID, PATIENT_ID, IDEM_KEY, Duration.ofMinutes(15));

        assertThat(result.getSeqNo()).isEqualTo(42);
    }

    @Test
    @DisplayName("幂等命中：直接返回既有单，不再扣减")
    void idempotencyHitSkipsDeduction() {
        Appointment existing = new Appointment();
        existing.setId(SAVED_ID);
        existing.setIdempotencyKey(IDEM_KEY);
        when(appointmentRepository.findByIdempotencyKey(IDEM_KEY)).thenReturn(Optional.of(existing));

        assertThat(service.book(SCHEDULE_ID, PATIENT_ID, IDEM_KEY, Duration.ofMinutes(15)).getId())
                .isEqualTo(SAVED_ID);

        verify(slotStockService, never()).tryReserve(anyLong(), anyInt());
        verify(scheduleRepository, never()).tryConsumeSlot(anyLong());
    }

    @Test
    @DisplayName("同一患者重复挂号：换个幂等键也拦得住")
    void duplicatePatientIsRejected() {
        givenSchedule(10);
        when(appointmentRepository.existsByScheduleIdAndPatientIdAndStatusIn(anyLong(), anyLong(), anyList()))
                .thenReturn(true);

        assertThatThrownBy(() -> service.book(SCHEDULE_ID, PATIENT_ID, "another-key", Duration.ofMinutes(15)))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).errorCode())
                .isEqualTo(ErrorCode.DUPLICATE_APPOINTMENT);

        verify(slotStockService, never()).tryReserve(anyLong(), anyInt());
    }

    @Test
    @DisplayName("并发下撞了占号唯一键：答 409「请勿重复预约」，不是 500")
    void uniqueKeyConflictIsTranslatedToDuplicateAppointment() {
        givenSchedule(10);
        givenNoDuplicate();
        givenReserve(SlotStockService.Outcome.DECREMENTED, 9);
        givenDatabaseDeductionSucceeds();
        givenSeqFromRedis();
        when(appointmentRepository.saveAndFlush(any(Appointment.class)))
                .thenThrow(new DataIntegrityViolationException("Duplicate entry for key 'uk_appt_active_patient'"));
        when(conflictProbe.findActiveAppointmentId(eq(SCHEDULE_ID), eq(PATIENT_ID), anyList()))
                .thenReturn(Optional.of(SAVED_ID));

        assertThatThrownBy(() -> service.book(SCHEDULE_ID, PATIENT_ID, IDEM_KEY, Duration.ofMinutes(15)))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).errorCode())
                .isEqualTo(ErrorCode.DUPLICATE_APPOINTMENT);
    }

    @Test
    @DisplayName("撞键但该患者并没有占号单：那是别的约束（如序号撞号），原样往上抛")
    void conflictWithoutAnActiveAppointmentIsNotSwallowed() {
        givenSchedule(10);
        givenNoDuplicate();
        givenReserve(SlotStockService.Outcome.DECREMENTED, 9);
        givenDatabaseDeductionSucceeds();
        givenSeqFromRedis();
        when(appointmentRepository.saveAndFlush(any(Appointment.class)))
                .thenThrow(new DataIntegrityViolationException("Duplicate entry for key 'uk_appt_schedule_seq'"));
        when(conflictProbe.findActiveAppointmentId(anyLong(), anyLong(), anyList()))
                .thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.book(SCHEDULE_ID, PATIENT_ID, IDEM_KEY, Duration.ofMinutes(15)))
                .as("真故障不能被翻译成「你别重复点」——那会把序号器降级的漏网悄悄盖掉")
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    @DisplayName("事务回滚时必须把 Redis 的号源还回去，否则号源凭空消失")
    void rollbackCompensatesRedis() {
        TransactionSynchronizationManager.initSynchronization();
        givenSchedule(10);
        givenNoDuplicate();
        givenReserve(SlotStockService.Outcome.DECREMENTED, 9);
        givenDatabaseDeductionSucceeds();
        givenSeqFromRedis();
        givenSaveAssignsId();

        service.book(SCHEDULE_ID, PATIENT_ID, IDEM_KEY, Duration.ofMinutes(15));

        // 补偿不是立刻发生的，要等事务结束 —— 提前补偿等于把号源还给了别人的事务
        verify(slotStockService, never()).compensate(anyLong(), anyInt());

        TransactionSynchronizationManager.getSynchronizations()
                .forEach(s -> s.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK));

        verify(slotStockService).compensate(SCHEDULE_ID, 1);
    }

    @Test
    @DisplayName("事务提交则不补偿，且回收任务在提交之后才投递")
    void commitDoesNotCompensateAndDefersRecycle() {
        TransactionSynchronizationManager.initSynchronization();
        givenSchedule(10);
        givenNoDuplicate();
        givenReserve(SlotStockService.Outcome.DECREMENTED, 9);
        givenDatabaseDeductionSucceeds();
        givenSeqFromRedis();
        givenSaveAssignsId();

        service.book(SCHEDULE_ID, PATIENT_ID, IDEM_KEY, Duration.ofMinutes(15));

        // 提交前不能投递：回收任务可能先于提交读到这条 id，然后把它当成脏数据
        verify(delayQueueService, never()).schedule(anyLong(), any());

        TransactionSynchronizationManager.getSynchronizations()
                .forEach(TransactionSynchronization::afterCommit);

        verify(delayQueueService).schedule(eq(SAVED_ID), any());
        verify(slotStockService, never()).compensate(anyLong(), anyInt());
    }

    // ------------------------------------------------------------ 桩

    private void givenSchedule(int remaining) {
        Schedule schedule = new Schedule();
        schedule.setId(SCHEDULE_ID);
        schedule.setDoctorId(3L);
        schedule.setDepartmentId(1L);
        schedule.setTotalSlots(10);
        schedule.setRemainingSlots(remaining);
        when(scheduleRepository.findById(SCHEDULE_ID)).thenReturn(Optional.of(schedule));
    }

    private void givenNoDuplicate() {
        when(appointmentRepository.existsByScheduleIdAndPatientIdAndStatusIn(anyLong(), anyLong(), anyList()))
                .thenReturn(false);
    }

    private void givenReserve(SlotStockService.Outcome outcome, long remaining) {
        when(slotStockService.tryReserve(SCHEDULE_ID, 1))
                .thenReturn(new SlotStockService.ReserveResult(outcome, remaining));
    }

    private void givenDatabaseDeductionSucceeds() {
        when(scheduleRepository.tryConsumeSlot(SCHEDULE_ID)).thenReturn(1);
    }

    private void givenSeqFromRedis() {
        when(redis.opsForValue()).thenReturn(valueOps);
        when(valueOps.increment(anyString())).thenReturn(1L);
    }

    /**
     * 模拟 JPA 的 ID 回填。
     * 返回的对象必须带上 id —— 否则 afterCommit 里 schedule(saved.getId(), ...) 传的是 null，
     * 而真实环境里 saveAndFlush 一定会回填 IDENTITY 主键。
     */
    private void givenSaveAssignsId() {
        when(appointmentRepository.saveAndFlush(any(Appointment.class))).thenAnswer(inv -> {
            Appointment toSave = inv.getArgument(0);
            toSave.setId(SAVED_ID);
            return toSave;
        });
    }
}
