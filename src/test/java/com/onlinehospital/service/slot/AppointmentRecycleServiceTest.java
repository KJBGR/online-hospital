package com.onlinehospital.service.slot;

import com.onlinehospital.domain.enums.AppointmentStatus;
import com.onlinehospital.repository.AppointmentRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Pageable;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 回收的批量编排：这一轮扫哪些单、单条失败怎么处理。
 *
 * 最要紧的两条：单条失败不能拖垮整批；失败后放不放回延迟队列，
 * 两条路径**必须不同**（延迟队列那条已经把自己摘出去了，扫描那条本来就会再来）。
 */
@ExtendWith(MockitoExtension.class)
class AppointmentRecycleServiceTest {

    private static final long RETRY_DELAY_SECONDS = 60L;

    @Mock
    private AppointmentExpiryService expiryService;
    @Mock
    private AppointmentRepository appointmentRepository;
    @Mock
    private DelayQueueService delayQueueService;

    private AppointmentRecycleService service;

    @BeforeEach
    void setUp() {
        service = new AppointmentRecycleService(expiryService, appointmentRepository,
                delayQueueService, RETRY_DELAY_SECONDS);
    }

    @Test
    @DisplayName("延迟队列：认领到的每一条都交给事务单元回收")
    void drainDeliversEveryClaimedAppointment() {
        when(delayQueueService.pollDue(200)).thenReturn(List.of(1L, 2L, 3L));
        when(expiryService.expire(anyLong())).thenReturn(RecycleOutcome.RECYCLED);

        AppointmentRecycleService.RecycleReport report = service.drainDelayQueue(200);

        assertThat(report.summary()).isEqualTo("delay-queue 扫描=3 回收=3 跳过=0 失败=0");
        verify(expiryService).expire(1L);
        verify(expiryService).expire(2L);
        verify(expiryService).expire(3L);
    }

    @Test
    @DisplayName("延迟队列空：一个都不碰")
    void drainOnEmptyQueueDoesNothing() {
        when(delayQueueService.pollDue(200)).thenReturn(List.of());

        AppointmentRecycleService.RecycleReport report = service.drainDelayQueue(200);

        assertThat(report.scanned()).isZero();
        verifyNoInteractions(expiryService);
    }

    @Test
    @DisplayName("分片扫描：把分片参数原样传给仓储，回收扫出来的每条")
    void sweepQueriesTheShardAndRecycles() {
        when(appointmentRepository.findExpiredIdsByShard(
                eq(AppointmentStatus.PENDING_PAYMENT), any(LocalDateTime.class),
                eq(4), eq(2), any(Pageable.class)))
                .thenReturn(List.of(11L, 12L));
        when(expiryService.expire(anyLong())).thenReturn(RecycleOutcome.RECYCLED);

        AppointmentRecycleService.RecycleReport report = service.sweepExpired(2, 4, 200);

        assertThat(report.summary()).isEqualTo("sweep#2/4 扫描=2 回收=2 跳过=0 失败=0");
    }

    @Test
    @DisplayName("分片总数为 0（调度中心异常）：归一到单分片，而不是取模除零崩掉")
    void zeroShardTotalIsNormalised() {
        when(appointmentRepository.findExpiredIdsByShard(
                any(), any(LocalDateTime.class), eq(1), eq(0), any(Pageable.class)))
                .thenReturn(List.of());

        AppointmentRecycleService.RecycleReport report = service.sweepExpired(0, 0, 200);

        assertThat(report.summary()).isEqualTo("sweep#0/1 扫描=0 回收=0 跳过=0 失败=0");
    }

    @Test
    @DisplayName("分片序号越界：不查库，直接空跑（而不是扫了别的分片那段）")
    void outOfRangeShardQueriesNothing() {
        AppointmentRecycleService.RecycleReport report = service.sweepExpired(5, 4, 200);

        assertThat(report.scanned()).isZero();
        verifyNoInteractions(appointmentRepository);
        verifyNoInteractions(expiryService);
    }

    @Test
    @DisplayName("中间一条失败不拖垮整批：其余照常回收，失败计入报告")
    void oneFailureDoesNotAbortTheBatch() {
        when(delayQueueService.pollDue(200)).thenReturn(List.of(1L, 2L, 3L));
        when(expiryService.expire(1L)).thenReturn(RecycleOutcome.RECYCLED);
        when(expiryService.expire(2L)).thenThrow(new org.springframework.dao.QueryTimeoutException("db down"));
        when(expiryService.expire(3L)).thenReturn(RecycleOutcome.RECYCLED);

        AppointmentRecycleService.RecycleReport report = service.drainDelayQueue(200);

        assertThat(report.summary()).isEqualTo("delay-queue 扫描=3 回收=2 跳过=0 失败=1");
        verify(expiryService).expire(3L);
    }

    @Test
    @DisplayName("跳过（已付款/已取消/被别人回收）计入跳过，不算失败")
    void skippedIsNotAFailure() {
        when(delayQueueService.pollDue(200)).thenReturn(List.of(1L, 2L));
        when(expiryService.expire(1L)).thenReturn(RecycleOutcome.RECYCLED);
        when(expiryService.expire(2L)).thenReturn(RecycleOutcome.SKIPPED);

        AppointmentRecycleService.RecycleReport report = service.drainDelayQueue(200);

        assertThat(report.summary()).isEqualTo("delay-queue 扫描=2 回收=1 跳过=1 失败=0");
    }

    @Test
    @DisplayName("延迟队列路径失败要放回去重试 —— 成员已经被摘掉了，不放回就只能干等下一轮扫描")
    void delayQueuePathRequeuesOnFailure() {
        when(delayQueueService.pollDue(200)).thenReturn(List.of(1L));
        when(expiryService.expire(1L)).thenThrow(new org.springframework.dao.QueryTimeoutException("db down"));

        service.drainDelayQueue(200);

        verify(delayQueueService).requeue(eq(1L), any(Instant.class));
    }

    @Test
    @DisplayName("扫描路径失败不放回队列 —— 否则会造出「失败一次就每分钟重试一次」的循环")
    void sweepPathDoesNotRequeueOnFailure() {
        when(appointmentRepository.findExpiredIdsByShard(
                any(), any(LocalDateTime.class), anyInt(), anyInt(), any(Pageable.class)))
                .thenReturn(List.of(1L));
        when(expiryService.expire(1L)).thenThrow(new org.springframework.dao.QueryTimeoutException("db down"));

        service.sweepExpired(0, 1, 200);

        verify(delayQueueService, never()).requeue(any(), any());
    }

    @Test
    @DisplayName("recycleDue 走注入进来的事务单元 —— 类内自调用会让 @Transactional 静默失效")
    void recycleDueGoesThroughTheInjectedBean() {
        when(expiryService.expire(7L)).thenReturn(RecycleOutcome.RECYCLED);

        assertThat(service.recycleDue(7L)).isEqualTo(RecycleOutcome.RECYCLED);

        verify(expiryService).expire(7L);
    }
}
