package com.onlinehospital.controller;

import com.onlinehospital.common.Result;
import com.onlinehospital.domain.entity.Appointment;
import com.onlinehospital.domain.enums.UserRole;
import com.onlinehospital.security.CurrentUserHolder;
import com.onlinehospital.security.RateLimit;
import com.onlinehospital.security.RequireRole;
import com.onlinehospital.service.slot.AppointmentService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 挂号单闭环：挂号 → 付款 → （取消） 。
 *
 * 付款与取消都只对患者本人开放 —— 号是他挂的，别人替他付款这件事在业务上不存在。
 * 查询则放开了工作人员（见 {@link AppointmentService#requireVisible}）。
 */
@RestController
@RequestMapping("/api/appointments")
public class AppointmentController {

    private final AppointmentService appointmentService;

    public AppointmentController(AppointmentService appointmentService) {
        this.appointmentService = appointmentService;
    }

    public record BookRequest(@NotNull Long scheduleId) {
    }

    public record AppointmentView(Long id,
                                  Long scheduleId,
                                  Long patientId,
                                  Long doctorId,
                                  Integer seqNo,
                                  String status,
                                  LocalDateTime expiresAt,
                                  LocalDateTime createdAt) {

        static AppointmentView of(Appointment appointment) {
            return new AppointmentView(appointment.getId(),
                    appointment.getScheduleId(),
                    appointment.getPatientId(),
                    appointment.getDoctorId(),
                    appointment.getSeqNo(),
                    appointment.getStatus().name(),
                    appointment.getExpiresAt(),
                    appointment.getCreatedAt());
        }
    }

    /**
     * 挂号。
     *
     * 幂等键走 {@code Idempotency-Key} 头而不是请求体：它是传输层的重试语义，
     * 放进请求体会让它看起来像业务字段，客户端会开始给它编有意义的值。
     */
    @PostMapping
    @RequireRole(UserRole.PATIENT)
    @RateLimit(usage = "appt:book", capacity = 5, refillPerSecond = 0.5)
    public Result<AppointmentView> book(@Valid @RequestBody BookRequest request,
                                        @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey) {
        Appointment appointment = appointmentService.book(
                request.scheduleId(), CurrentUserHolder.requireUserId(), idempotencyKey);
        return Result.ok(AppointmentView.of(appointment));
    }

    @GetMapping("/mine")
    @RequireRole(UserRole.PATIENT)
    public Result<List<AppointmentView>> mine() {
        return Result.ok(appointmentService.mine(CurrentUserHolder.requireUserId()).stream()
                .map(AppointmentView::of)
                .toList());
    }

    @GetMapping("/{id}")
    @RequireRole
    public Result<AppointmentView> detail(@PathVariable Long id) {
        return Result.ok(AppointmentView.of(
                appointmentService.requireVisible(id, CurrentUserHolder.require())));
    }

    @PostMapping("/{id}/pay")
    @RequireRole(UserRole.PATIENT)
    public Result<AppointmentView> pay(@PathVariable Long id) {
        return Result.ok(AppointmentView.of(
                appointmentService.pay(id, CurrentUserHolder.requireUserId())));
    }

    @PostMapping("/{id}/cancel")
    @RequireRole(UserRole.PATIENT)
    public Result<AppointmentView> cancel(@PathVariable Long id) {
        return Result.ok(AppointmentView.of(
                appointmentService.cancel(id, CurrentUserHolder.requireUserId())));
    }
}
