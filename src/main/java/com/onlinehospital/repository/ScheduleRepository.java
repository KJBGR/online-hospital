package com.onlinehospital.repository;

import com.onlinehospital.domain.entity.Schedule;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

public interface ScheduleRepository extends JpaRepository<Schedule, Long> {

    Optional<Schedule> findByDoctorIdAndWorkDateAndPeriod(Long doctorId, LocalDate workDate, String period);

    List<Schedule> findByDepartmentIdAndWorkDateGreaterThanEqualOrderByWorkDateAscPeriodAsc(
            Long departmentId, LocalDate from);

    /**
     * 科室的排班查询（含上界）。
     *
     * 之所以要闭区间版本而不是取「from 之后全部」再在内存里截断：
     * 后者会把该科室未来的所有排班行都读出来，随日期推移无限增长 ——
     * 一个查询接口的内存占用不该由数据量决定。
     */
    List<Schedule> findByDepartmentIdAndWorkDateBetweenOrderByWorkDateAscPeriodAsc(
            Long departmentId, LocalDate from, LocalDate to);

    /**
     * 扣减一个号源 —— 单条 SQL，靠 InnoDB 行锁保证原子。
     *
     * 这是 Redis 不可用时的兜底路径，也是「Redis 说扣成功、DB 必须能复核」的核对点。
     * remaining_slots > 0 写在 WHERE 里而不是先查后改：先查后改在并发下必然超卖。
     *
     * <b>status 那一行必须写在扣减之前，而且判断的是扣减</b>前<b>的值。</b>
     * MySQL 的 SET 从左往右求值，后面的赋值**看得见**前面已经改过的列
     * （官方手册原话：Single-table UPDATE assignments are generally evaluated from left to right）。
     * 原先把它放在扣减之后、又写成 {@code remaining_slots - 1 = 0}，那个 {@code remaining_slots}
     * 已经是扣完的值 —— 于是余量 2→1 时也算「减 1 等于 0」，在**还剩一个号**的时候就标成了 FULL。
     * 而 WHERE 里 {@code status = 'OPEN'} 是并列条件，最后那个号从此再也扣不动：
     * {@code remaining_slots = 1} 与 {@code status = 'FULL'} 一起留在库里，每个排班永久损失一个号，
     * 且全程不报错 —— 表现只是「约满得比总号数早一个」。
     * （2026-09-24 由 {@code ReservationConcurrencyIntegrationTest} 量出来：40 线程抢 20 个号，
     * 卖出 19 个，DB 剩 1、Redis 剩 1、状态 FULL。）
     *
     * 改成「先判后扣、判扣减前的值」后，两种求值语义下都成立：若赋值看得见前面的改动，
     * status 写在最前面看到的就是原值；若所有赋值都看原值，也一样。
     * <b>别为了「顺序整齐」把它挪回 remaining_slots 后面。</b>
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query(value = """
            UPDATE schedule
               SET status = CASE WHEN remaining_slots = 1 THEN 'FULL' ELSE status END,
                   remaining_slots = remaining_slots - 1,
                   version = version + 1
             WHERE id = :id
               AND remaining_slots > 0
               AND status = 'OPEN'
            """, nativeQuery = true)
    int tryConsumeSlot(@Param("id") Long id);

    /**
     * 带版本号的 CAS 扣减。用于「Redis 扣减成功后把结果回写 DB」这条路径 ——
     * 回写时若版本变了，说明别人已经改过，必须放弃而不是覆盖。
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query(value = """
            UPDATE schedule
               SET remaining_slots = remaining_slots - 1,
                   version = version + 1
             WHERE id = :id
               AND version = :version
               AND remaining_slots > 0
               AND status = 'OPEN'
            """, nativeQuery = true)
    int tryConsumeSlotWithVersion(@Param("id") Long id, @Param("version") Long version);

    /**
     * 归还一个号源（超时回收 / 取消预约）。
     *
     * remaining_slots < total_slots 这个上界不能省：回收任务重跑一次就会凭空多出号源，
     * 而重跑在分布式调度下是常态，不是异常。
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query(value = """
            UPDATE schedule
               SET remaining_slots = remaining_slots + 1,
                   version = version + 1,
                   status = CASE WHEN status = 'FULL' THEN 'OPEN' ELSE status END
             WHERE id = :id
               AND remaining_slots < total_slots
            """, nativeQuery = true)
    int releaseSlot(@Param("id") Long id);
}
