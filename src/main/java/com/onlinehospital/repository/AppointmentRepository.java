package com.onlinehospital.repository;

import com.onlinehospital.domain.entity.Appointment;
import com.onlinehospital.domain.enums.AppointmentStatus;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface AppointmentRepository extends JpaRepository<Appointment, Long> {

    Optional<Appointment> findByIdempotencyKey(String idempotencyKey);

    List<Appointment> findByPatientIdOrderByCreatedAtDesc(Long patientId);

    /**
     * 扫出超时未支付的挂号单。分片调度的每个分片各扫一段。
     *
     * 返回 id 而不是实体：回收是「CAS 改了才算数」的，
     * 把实体读进持久化上下文再改，等于把并发控制交给了 JPA 的版本号，
     * 而这里要的是数据库层面的「谁先改谁赢」。
     */
    @Query("""
            SELECT a.id FROM Appointment a
             WHERE a.status = :status
               AND a.expiresAt IS NOT NULL
               AND a.expiresAt < :now
               AND MOD(a.id, :shardTotal) = :shardIndex
             ORDER BY a.id
            """)
    List<Long> findExpiredIdsByShard(@Param("status") AppointmentStatus status,
                                     @Param("now") LocalDateTime now,
                                     @Param("shardTotal") int shardTotal,
                                     @Param("shardIndex") int shardIndex,
                                     Pageable pageable);

    /**
     * 状态迁移的 CAS。返回受影响行数，0 表示已被别人改过（或状态已不是 expected）——
     * 调用方必须据此判断，不能假定成功。
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            UPDATE Appointment a
               SET a.status = :next
             WHERE a.id = :id
               AND a.status = :expected
            """)
    int compareAndSetStatus(@Param("id") Long id,
                            @Param("expected") AppointmentStatus expected,
                            @Param("next") AppointmentStatus next);

    List<Appointment> findByIdInOrderByIdAsc(Collection<Long> ids);

    /**
     * 同一患者对同一排班是否已有未结束的单 —— 挡住「一个人抢多个号」。
     *
     * 这是**先查后插**，并发下两个请求会同时查到「没有」。真正的兜底是数据库那条
     * {@code uk_appt_active_patient} 唯一键；撞键之后要问「是不是这个患者已经占着号了」，
     * 得走 {@link AppointmentConflictProbe}（那时 Session 已经不能用了，这里任何派生查询都会炸）。
     */
    boolean existsByScheduleIdAndPatientIdAndStatusIn(Long scheduleId,
                                                      Long patientId,
                                                      Collection<AppointmentStatus> statuses);

    /** 序号兜底分配用。并发下会撞，靠 (schedule_id, seq_no) 唯一索引挡住。 */
    @Query("SELECT COALESCE(MAX(a.seqNo), 0) FROM Appointment a WHERE a.scheduleId = :scheduleId")
    int maxSeqNo(@Param("scheduleId") Long scheduleId);
}
