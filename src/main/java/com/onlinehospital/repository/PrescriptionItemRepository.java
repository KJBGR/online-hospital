package com.onlinehospital.repository;

import com.onlinehospital.domain.entity.PrescriptionItem;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Collection;
import java.util.List;

public interface PrescriptionItemRepository extends JpaRepository<PrescriptionItem, Long> {

    List<PrescriptionItem> findByPrescriptionIdOrderByIdAsc(Long prescriptionId);

    List<PrescriptionItem> findByPrescriptionIdIn(Collection<Long> prescriptionIds);
}
