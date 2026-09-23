package com.onlinehospital.service.slot;

import com.onlinehospital.common.BizException;
import com.onlinehospital.common.ErrorCode;
import com.onlinehospital.domain.entity.Schedule;
import com.onlinehospital.domain.enums.ScheduleStatus;
import com.onlinehospital.repository.ScheduleRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.LocalDate;
import java.util.List;
import java.util.Set;

/**
 * 排班的查询与发布。
 *
 * <b>发布是 upsert，而且改总量时必须同步收掉余量。</b>
 * 排班表上 total 与 remaining 是两个独立的列，改一个不动另一个就会让
 * 「已售出 = total - remaining」这个数悄悄变成负数 —— 而 remaining 比 total 大
 * 这件事在任何一处校验里都不会报错，只会让后续的 {@code releaseSlot} 被上界挡住
 * （那条 UPDATE 里有 {@code remaining_slots < total_slots}），于是号源还不回去，
 * 而失败现场只有一条 error 日志。
 */
@Service
public class ScheduleService {

    private static final Logger log = LoggerFactory.getLogger(ScheduleService.class);

    /** period 是 VARCHAR(8)，取值就这两个。写成白名单而不是枚举，是因为它同时要当查询条件用。 */
    private static final Set<String> PERIODS = Set.of("AM", "PM");

    private final ScheduleRepository scheduleRepository;
    private final SlotStockService slotStockService;

    public ScheduleService(ScheduleRepository scheduleRepository, SlotStockService slotStockService) {
        this.scheduleRepository = scheduleRepository;
        this.slotStockService = slotStockService;
    }

    public List<Schedule> list(Long departmentId, LocalDate from, int days) {
        LocalDate start = from == null ? LocalDate.now() : from;
        // days 上限 31：不设上限的话一次请求能把整年的排班拉出来，而这只是个展示接口
        int span = Math.min(Math.max(days, 1), 31);
        return scheduleRepository.findByDepartmentIdAndWorkDateBetweenOrderByWorkDateAscPeriodAsc(
                departmentId, start, start.plusDays(span - 1L));
    }

    public Schedule require(Long scheduleId) {
        return scheduleRepository.findById(scheduleId)
                .orElseThrow(() -> new BizException(ErrorCode.NOT_FOUND, "排班不存在"));
    }

    /**
     * 发布或修改一个号源池。
     *
     * @param totalSlots 该时段的总号数。已约出的部分不能超过它 —— 那意味着要收回别人手里的号。
     */
    @Transactional
    public Schedule publish(Long doctorId, Long departmentId, LocalDate workDate, String period, int totalSlots) {
        if (workDate == null) {
            throw new BizException(ErrorCode.BAD_REQUEST, "排班日期不能为空");
        }
        String normalizedPeriod = period == null ? "" : period.trim().toUpperCase();
        if (!PERIODS.contains(normalizedPeriod)) {
            throw new BizException(ErrorCode.BAD_REQUEST, "时段只能是 " + PERIODS);
        }
        if (totalSlots <= 0) {
            throw new BizException(ErrorCode.BAD_REQUEST, "号源总数必须为正数");
        }
        if (workDate.isBefore(LocalDate.now())) {
            // 不是不能补录历史排班，是补录历史排班没有意义且会让号源总数对不上账
            throw new BizException(ErrorCode.BAD_REQUEST, "不能发布过去日期的排班");
        }

        return scheduleRepository.findByDoctorIdAndWorkDateAndPeriod(doctorId, workDate, normalizedPeriod)
                .map(existing -> resize(existing, totalSlots))
                .orElseGet(() -> create(doctorId, departmentId, workDate, normalizedPeriod, totalSlots));
    }

    private Schedule create(Long doctorId, Long departmentId, LocalDate workDate, String period, int totalSlots) {
        Schedule schedule = new Schedule();
        schedule.setDoctorId(doctorId);
        schedule.setDepartmentId(departmentId);
        schedule.setWorkDate(workDate);
        schedule.setPeriod(period);
        schedule.setTotalSlots(totalSlots);
        schedule.setRemainingSlots(totalSlots);
        schedule.setStatus(ScheduleStatus.OPEN);

        Schedule saved = scheduleRepository.saveAndFlush(schedule);
        // 新排班没有库存键，这里不预热也行（挂号时会走 NOT_WARMED → 预热重试），
        // 但那一次挂号会多一个 Redis 往返且要走降级日志。主动预热掉它。
        afterCommit(() -> slotStockService.warmUp(saved.getId(), saved.getRemainingSlots(), saved.getTotalSlots()));
        log.info("排班已发布 scheduleId={} doctorId={} {} {} 号源={}",
                saved.getId(), doctorId, workDate, period, totalSlots);
        return saved;
    }

    private Schedule resize(Schedule existing, int totalSlots) {
        int consumed = existing.getTotalSlots() - existing.getRemainingSlots();
        if (totalSlots < consumed) {
            throw new BizException(ErrorCode.BAD_REQUEST,
                    String.format("该时段已约出 %d 个号，总量不能减到 %d", consumed, totalSlots));
        }

        existing.setTotalSlots(totalSlots);
        existing.setRemainingSlots(totalSlots - consumed);
        // 加号时要把 FULL 收回 OPEN，否则涨了总量也约不到 ——
        // remaining_slots > 0 与 status = 'OPEN' 在扣减 SQL 里是**并列**条件。
        if (existing.getStatus() == ScheduleStatus.FULL && existing.getRemainingSlots() > 0) {
            existing.setStatus(ScheduleStatus.OPEN);
        }
        if (existing.getStatus() == ScheduleStatus.OPEN && existing.getRemainingSlots() == 0) {
            existing.setStatus(ScheduleStatus.FULL);
        }

        Schedule saved = scheduleRepository.saveAndFlush(existing);
        // 库存键是 setIfAbsent 预热的，改总量后它不会自己更新。不清掉的话 Redis 会一直用旧总量，
        // 于是「Redis 说还有号，DB 已经满了」—— 扣减走 Redis 成功、DB 兜底那句 UPDATE 却返回 0 行，
        // 结果是 ReservationService 抛 SLOT_SOLD_OUT 而 Redis 那边已经扣了，靠补偿才还得回来。
        afterCommit(() -> slotStockService.evict(saved.getId()));
        log.info("排班已调整 scheduleId={} 总量={} 余量={}", saved.getId(), saved.getTotalSlots(), saved.getRemainingSlots());
        return saved;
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
