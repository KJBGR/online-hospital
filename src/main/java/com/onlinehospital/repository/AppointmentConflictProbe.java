package com.onlinehospital.repository;

import com.onlinehospital.domain.enums.AppointmentStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

/**
 * 在「INSERT 撞了唯一键」之后，问一句「是不是这个患者已经占着号了」。
 *
 * 这个类存在的唯一理由，是两处都必须绕开 JPA，而它们各自都是量出来的：
 *
 * <b>一、不能用 JPA 查。</b>{@code saveAndFlush} 撞唯一键抛
 * {@code DataIntegrityViolationException} 之后，Hibernate 会把这个 Session 标成
 * 「出过异常、不许再 flush」，于是紧接着的任何一次 JPQL 查询 —— Spring Data 的派生查询
 * 也是 —— 都会在 auto-flush 那一步自己抛
 * {@code AssertionFailure: null id in ... entry (don't flush the Session after an exception occurs)}。
 * 表现是：真正的原因（撞了哪个唯一键）被这层断言盖住，冲突翻译整个失效。
 * 2026-09-24 实测，40 线程同患者抢号，39 个失败方里 12 个报的就是这一条。
 * JDBC 不经过持久化上下文，这个状态与它无关。
 *
 * <b>二、不能用普通 SELECT 查。</b>事务跑在 REPEATABLE READ 下，读视图在事务第一次读的时候
 * 就定下了，而赢家是在那之后才提交的 —— 普通 SELECT 看不见它。（看得见的话，本次插入
 * 本来也不会撞键。）所以这里必须用 {@code FOR UPDATE}：锁定读总是读**最新已提交**版本。
 * 这一句不是「顺手加的锁」，去掉它这个方法就查不到赢家，翻译会静默退回 500。
 * 已量过（2026-09-24，把 FOR UPDATE 删掉重跑 {@code ReservationConcurrencyIntegrationTest}）：
 * {@code samePatientCannotHoldMoreThanOneSlot} 由 4/4 绿变成该用例红：有 12 个失败方是裸的
 * {@code DataIntegrityViolationException}（{@code code=null}），即探针一次都没查回赢家
 * —— 其余失败方是在早检查那一步就被挡下的，没有走到插入。
 *
 * 代价很小：只在失败路径上执行一次，而且此时赢家那一行**确实存在**，
 * 拿到的是记录锁而不是间隙锁 —— 不会去锁一段没人插得进去的区间。
 */
@Repository
public class AppointmentConflictProbe {

    private final JdbcTemplate jdbcTemplate;

    public AppointmentConflictProbe(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /**
     * 该患者在这个排班下是否已经有一张仍占着号源的单。
     *
     * @return 既有单的 id（多条时取最小的一条）；没有则空
     */
    public Optional<Long> findActiveAppointmentId(Long scheduleId, Long patientId,
                                                  Collection<AppointmentStatus> statuses) {
        if (statuses.isEmpty()) {
            return Optional.empty();
        }

        String placeholders = String.join(", ", statuses.stream().map(s -> "?").toList());
        List<Object> args = new ArrayList<>();
        args.add(scheduleId);
        args.add(patientId);
        statuses.forEach(status -> args.add(status.name()));

        List<Long> ids = jdbcTemplate.queryForList("""
                SELECT id
                  FROM appointment
                 WHERE schedule_id = ?
                   AND patient_id = ?
                   AND status IN (%s)
                 ORDER BY id
                 LIMIT 1
                 FOR UPDATE
                """.formatted(placeholders), Long.class, args.toArray());

        return ids.stream().findFirst();
    }
}
