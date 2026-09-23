package com.onlinehospital.repository;

import com.onlinehospital.domain.entity.Consultation;
import com.onlinehospital.domain.enums.ConsultationStatus;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

public interface ConsultationRepository extends JpaRepository<Consultation, Long> {

    Optional<Consultation> findByAppointmentId(Long appointmentId);

    List<Consultation> findByDoctorIdAndStatusOrderByCreatedAtAsc(Long doctorId, ConsultationStatus status);

    List<Consultation> findByPatientIdOrderByCreatedAtDesc(Long patientId);

    /**
     * 对账任务取样。取最近的一批而不是随机：出问题的投影几乎总是最近被改过的，
     * 而随机取样的覆盖率在总量大之后趋近于零。
     */
    List<Consultation> findTop50ByOrderByIdDesc();

    /**
     * 状态迁移 CAS，同时推进 last_seq 与两个时间戳。
     *
     * seq 与 status 必须在**同一条 UPDATE** 里推进：分开写就会出现
     * 「状态改了但 seq 没动」的中间态，而事件表按 seq 定位，
     * 读侧会因此丢掉或重复回放一条事件。
     *
     * 时间戳的语义是**先写者胜**：{@code COALESCE(c.startedAt, :startedAt)} 在原值非空时
     * 保留原值，只在它是 NULL 时才落参数。所以 startedAt 记的永远是「第一次进入 IN_PROGRESS」，
     * PENDING_REVIEW → IN_PROGRESS（审方打回）不会把它覆盖成第二次的时刻 ——
     * 否则「问诊时长」会被一次改方重置。
     *
     * <b>参数顺序不能反过来写成 {@code COALESCE(:startedAt, c.startedAt)}。</b>
     * 那样确实是「参数为空则保原值」的等价写法，但 Hibernate 6.4 在
     * {@code BaseSqmToSqlAstConverter.visitSetClause} 里按 COALESCE 的**第一个参数**推表达式类型，
     * 而绑定参数在这一步还没定型，于是抛出
     * {@code NullPointerException: ... getKeyExpressible(...) is null}
     * —— 报在查询翻译期，跟参数传什么值毫无关系，五个集成用例会一起红。
     * 用属性路径打头就没有这个问题（类型来自实体映射）。
     *
     * 之所以把两列塞进这一句而不是再发一条 UPDATE：两条语句之间会留下
     * 「状态已变、时间戳还没写」的中间态，而那个中间态正好会被时长统计读到。
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            UPDATE Consultation c
               SET c.status = :next,
                   c.lastSeq = :nextSeq,
                   c.version = c.version + 1,
                   c.startedAt = COALESCE(c.startedAt, :startedAt),
                   c.finishedAt = COALESCE(c.finishedAt, :finishedAt)
             WHERE c.id = :id
               AND c.status = :expected
               AND c.lastSeq = :expectedSeq
            """)
    int compareAndSetStatusAndSeq(@Param("id") Long id,
                                  @Param("expected") ConsultationStatus expected,
                                  @Param("next") ConsultationStatus next,
                                  @Param("expectedSeq") Long expectedSeq,
                                  @Param("nextSeq") Long nextSeq,
                                  @Param("startedAt") LocalDateTime startedAt,
                                  @Param("finishedAt") LocalDateTime finishedAt);
}
