package com.onlinehospital.controller;

import com.onlinehospital.common.Result;
import com.onlinehospital.domain.entity.Schedule;
import com.onlinehospital.domain.enums.UserRole;
import com.onlinehospital.security.RequireRole;
import com.onlinehospital.service.slot.ScheduleService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.util.List;

/**
 * 排班查询与发布。
 *
 * 查询对任何已登录用户开放（患者要先看号才能挂），发布只有管理员能做。
 * 发布没有下放给医生：号源总量是医院的排班安排，不是医生在自己表上加减的数字。
 */
@RestController
@RequestMapping("/api/schedules")
public class ScheduleController {

    private final ScheduleService scheduleService;

    public ScheduleController(ScheduleService scheduleService) {
        this.scheduleService = scheduleService;
    }

    public record ScheduleView(Long id,
                               Long doctorId,
                               Long departmentId,
                               LocalDate workDate,
                               String period,
                               Integer totalSlots,
                               Integer remainingSlots,
                               String status) {

        static ScheduleView of(Schedule schedule) {
            return new ScheduleView(schedule.getId(),
                    schedule.getDoctorId(),
                    schedule.getDepartmentId(),
                    schedule.getWorkDate(),
                    schedule.getPeriod(),
                    schedule.getTotalSlots(),
                    schedule.getRemainingSlots(),
                    schedule.getStatus().name());
        }
    }

    /**
     * 发布排班。日期已经是 {@link LocalDate}，Jackson 默认按 ISO 解析，
     * 客户端传 {@code "2026-09-24"} 即可 —— 这里不额外配 pattern，
     * 自定义格式会让「传了带时间的字符串」这种输入静默失败。
     */
    public record PublishRequest(@NotNull Long doctorId,
                                 @NotNull Long departmentId,
                                 @NotNull LocalDate workDate,
                                 @NotBlank String period,
                                 @NotNull @Min(1) @Max(200) Integer totalSlots) {
    }

    @GetMapping
    @RequireRole
    public Result<List<ScheduleView>> list(
            @RequestParam Long departmentId,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(defaultValue = "7") int days) {
        return Result.ok(scheduleService.list(departmentId, from, days).stream()
                .map(ScheduleView::of)
                .toList());
    }

    @GetMapping("/{id}")
    @RequireRole
    public Result<ScheduleView> detail(@PathVariable Long id) {
        return Result.ok(ScheduleView.of(scheduleService.require(id)));
    }

    @PostMapping
    @RequireRole(UserRole.ADMIN)
    public Result<ScheduleView> publish(@Valid @RequestBody PublishRequest request) {
        Schedule schedule = scheduleService.publish(request.doctorId(),
                request.departmentId(),
                request.workDate(),
                request.period(),
                request.totalSlots());
        return Result.ok(ScheduleView.of(schedule));
    }
}
