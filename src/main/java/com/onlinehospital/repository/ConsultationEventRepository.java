package com.onlinehospital.repository;

import com.onlinehospital.domain.entity.ConsultationEvent;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;

/**
 * 只有读和追加，没有 update / delete —— 这是 append-only 在类型层面的落实。
 */
public interface ConsultationEventRepository extends JpaRepository<ConsultationEvent, Long> {

    List<ConsultationEvent> findByConsultationIdOrderBySeqAsc(Long consultationId);

    List<ConsultationEvent> findByConsultationIdAndSeqGreaterThanOrderBySeqAsc(Long consultationId, Long seq);

    @Query("SELECT COALESCE(MAX(e.seq), 0) FROM ConsultationEvent e WHERE e.consultationId = :id")
    long maxSeq(@Param("id") Long consultationId);
}
