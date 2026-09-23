package com.onlinehospital.service.slot;

import com.onlinehospital.domain.entity.Appointment;
import com.onlinehospital.domain.enums.AppointmentStatus;
import com.onlinehospital.repository.AppointmentRepository;
import com.onlinehospital.repository.ScheduleRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * 单张单的回收。这里锁的性质只有一条最要紧：
 *
 * <b>CAS 没赢就绝不碰号源。</b>
 * 回收任务重跑、延迟队列与分片扫描撞车，都是常态。若哪次改写让「CAS 返回 0」也走到
 * 释放号源那一步，表现是号源被反复归还（直到撞上 remaining_slots < total_slots 的上界
 * 才停），而日志里一片正常。
 */
@ExtendWith(MockitoExtension.class)
class AppointmentExpiryServiceTest {

    private static final Long APPOINTMENT_ID = 555L;
    private static final Long SCHEDULE_ID = 100L;

    @Mock
    private AppointmentRepository appointmentRepository;
    @Mock
    private ScheduleRepository scheduleRepository;
    @Mock
    private SlotStockService slotStockService;
    @Mock
    private DelayQueueService delayQueueService;

    private AppointmentExpiryService service;

    @BeforeEach
    void setUp() {
        service = new AppointmentExpiryService(appointmentRepository, scheduleRepository,
                slotStockService, delayQueueService);
    }

    @AfterEach
    void tearDown() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    @DisplayName("CAS 抢到所有权：DB 与 Redis 两边都归还，并清掉延迟队列成员")
    void casWinReleasesTheSlot() {
        givenAppointment();
        when(appointmentRepository.compareAndSetStatus(
                APPOINTMENT_ID, AppointmentStatus.PENDING_PAYMENT, AppointmentStatus.EXPIRED)).thenReturn(1);
        when(scheduleRepository.releaseSlot(SCHEDULE_ID)).thenReturn(1);

        assertThat(service.expire(APPOINTMENT_ID)).isEqualTo(RecycleOutcome.RECYCLED);

        verify(scheduleRepository).releaseSlot(SCHEDULE_ID);
        verify(slotStockService).release(SCHEDULE_ID, 1);
        verify(delayQueueService).cancel(APPOINTMENT_ID);
    }

    @Test
    @DisplayName("CAS 没抢到（已付款/已取消/被别人回收）：一步都不碰号源")
    void casLossNeverTouchesTheSlot() {
        givenAppointment();
        when(appointmentRepository.compareAndSetStatus(
                APPOINTMENT_ID, AppointmentStatus.PENDING_PAYMENT, AppointmentStatus.EXPIRED)).thenReturn(0);

        assertThat(service.expire(APPOINTMENT_ID)).isEqualTo(RecycleOutcome.SKIPPED);

        verify(scheduleRepository, never()).releaseSlot(any());
        verify(slotStockService, never()).release(any(), anyInt());
        verify(delayQueueService, never()).cancel(any());
    }

    @Test
    @DisplayName("单子不存在：报 NOT_FOUND，不做任何状态迁移")
    void missingAppointmentIsReported() {
        when(appointmentRepository.findById(APPOINTMENT_ID)).thenReturn(Optional.empty());

        assertThat(service.expire(APPOINTMENT_ID)).isEqualTo(RecycleOutcome.NOT_FOUND);

        verify(appointmentRepository, never()).compareAndSetStatus(any(), any(), any());
        verify(scheduleRepository, never()).releaseSlot(any());
    }

    @Test
    @DisplayName("DB 上界挡住归还（剩余已等于总量）：仍算回收成功，Redis 侧照常归还")
    void databaseRefusalStillAttemptsRedis() {
        givenAppointment();
        when(appointmentRepository.compareAndSetStatus(
                APPOINTMENT_ID, AppointmentStatus.PENDING_PAYMENT, AppointmentStatus.EXPIRED)).thenReturn(1);
        // 0 行 = remaining_slots 已经等于 total_slots，再还就是凭空造号
        when(scheduleRepository.releaseSlot(SCHEDULE_ID)).thenReturn(0);

        assertThat(service.expire(APPOINTMENT_ID)).isEqualTo(RecycleOutcome.RECYCLED);

        // Redis 侧仍然要还：DB 已满时 Redis 本就在上界，Lua 会自己拒绝；
        // 而若两边已经漂了，这一步是往真相靠而不是远离。
        verify(slotStockService).release(SCHEDULE_ID, 1);
    }

    @Test
    @DisplayName("Redis 归还推迟到事务提交之后，提交前一步都不做")
    void redisReleaseWaitsForCommit() {
        givenAppointment();
        when(appointmentRepository.compareAndSetStatus(
                APPOINTMENT_ID, AppointmentStatus.PENDING_PAYMENT, AppointmentStatus.EXPIRED)).thenReturn(1);
        when(scheduleRepository.releaseSlot(SCHEDULE_ID)).thenReturn(1);

        TransactionSynchronizationManager.initSynchronization();
        service.expire(APPOINTMENT_ID);

        // 此刻 DB 还没提交，Redis 绝不能已经还了 —— 否则回滚就把号还多了
        verify(slotStockService, never()).release(any(), anyInt());

        TransactionSynchronizationManager.getSynchronizations()
                .forEach(TransactionSynchronization::afterCommit);

        verify(slotStockService).release(SCHEDULE_ID, 1);
        verify(delayQueueService).cancel(APPOINTMENT_ID);
    }

    @Test
    @DisplayName("事务回滚：Redis 侧一步都没动过，不需要补偿")
    void rollbackNeverReachesRedis() {
        givenAppointment();
        when(appointmentRepository.compareAndSetStatus(
                APPOINTMENT_ID, AppointmentStatus.PENDING_PAYMENT, AppointmentStatus.EXPIRED)).thenReturn(1);
        when(scheduleRepository.releaseSlot(SCHEDULE_ID)).thenReturn(1);

        TransactionSynchronizationManager.initSynchronization();
        service.expire(APPOINTMENT_ID);

        TransactionSynchronizationManager.getSynchronizations()
                .forEach(s -> s.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK));

        verify(slotStockService, never()).release(any(), anyInt());
        verify(delayQueueService, never()).cancel(any());
    }

    @Test
    @DisplayName("DB 异常向上抛（让批量层能计失败），且不会已经还了 Redis")
    void databaseFailurePropagatesWithoutTouchingRedis() {
        givenAppointment();
        when(appointmentRepository.compareAndSetStatus(any(), any(), any()))
                .thenThrow(new org.springframework.dao.QueryTimeoutException("db down"));

        assertThatThrownBy(() -> service.expire(APPOINTMENT_ID))
                .isInstanceOf(org.springframework.dao.QueryTimeoutException.class);

        verify(slotStockService, never()).release(any(), anyInt());
    }

    private void givenAppointment() {
        Appointment appointment = new Appointment();
        appointment.setId(APPOINTMENT_ID);
        appointment.setScheduleId(SCHEDULE_ID);
        appointment.setStatus(AppointmentStatus.PENDING_PAYMENT);
        when(appointmentRepository.findById(eq(APPOINTMENT_ID))).thenReturn(Optional.of(appointment));
    }
}
