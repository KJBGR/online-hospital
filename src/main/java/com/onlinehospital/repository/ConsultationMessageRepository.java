package com.onlinehospital.repository;

import com.onlinehospital.domain.entity.ConsultationMessage;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface ConsultationMessageRepository extends JpaRepository<ConsultationMessage, Long> {

    List<ConsultationMessage> findByConsultationIdOrderByIdAsc(Long consultationId);

    /** 增量拉取：客户端报最后一条的 id，只取之后的 */
    List<ConsultationMessage> findByConsultationIdAndIdGreaterThanOrderByIdAsc(Long consultationId, Long afterId);

    /**
     * 幂等键命中查。消费重投时先走这里 ——
     * 与唯一索引相比它省一次异常，但不能替代唯一索引（并发下两者都会漏）。
     */
    Optional<ConsultationMessage> findByConsultationIdAndClientMsgId(Long consultationId, String clientMsgId);
}
