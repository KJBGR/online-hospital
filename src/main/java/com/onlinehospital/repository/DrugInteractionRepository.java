package com.onlinehospital.repository;

import com.onlinehospital.domain.entity.DrugInteraction;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;

public interface DrugInteractionRepository extends JpaRepository<DrugInteraction, Long> {

    /**
     * 一张处方内部的两两相互作用：两端都落在处方药集合里的边。
     *
     * 方向有意义 —— 返回的是边，调用方按 from → to 呈现，
     * 不去重成「这两个药有冲突」（那样会丢掉「谁影响谁」这个关键信息，
     * 而临床上该换掉的通常是底物那一侧）。
     */
    @Query("""
            SELECT i FROM DrugInteraction i
             WHERE i.fromDrugId IN :drugIds
               AND i.toDrugId IN :drugIds
            """)
    List<DrugInteraction> findWithin(@Param("drugIds") Collection<Long> drugIds);

    /** 单药向外的影响面，用于「加这个药之前先看它会碰谁」 */
    List<DrugInteraction> findByFromDrugId(Long fromDrugId);

    /**
     * 有向图的多跳可达查询：从处方里的药出发，沿边方向走，看最终是否落回处方药集合。
     *
     * 为什么需要它：酶抑制/诱导是会传导的 —— A 抑制 CYP3A4、B 是 CYP3A4 底物，
     * 这两条边本身构成直接冲突；但当中间还有一个代谢环节时，只看一跳会漏。
     * depth 一并返回，便于把「直接冲突」和「经 N 步传导」分开呈现给药师。
     *
     * 边界（写清楚，别被追问打穿）：depth 上限由调用方给，默认 2。
     * 传导路径只是**提示**，不作为阻断依据 —— 阻断只看直接边。
     * 原因：多跳路径的临床证据强度远弱于直接相互作用，拿它阻断处方会误伤。
     */
    @Query(value = """
            WITH RECURSIVE reach AS (
                SELECT i.from_drug_id, i.to_drug_id, i.severity, i.mechanism,
                       i.description, i.requires_action, 1 AS depth
                  FROM drug_interaction i
                 WHERE i.from_drug_id IN (:drugIds)
                UNION ALL
                SELECT r.from_drug_id, di.to_drug_id, di.severity, di.mechanism,
                       di.description, di.requires_action, r.depth + 1
                  FROM reach r
                  JOIN drug_interaction di ON di.from_drug_id = r.to_drug_id
                 WHERE r.depth < :maxDepth
                   AND di.to_drug_id IN (:drugIds)
            )
            SELECT from_drug_id AS fromDrugId,
                   to_drug_id   AS toDrugId,
                   severity     AS severity,
                   mechanism    AS mechanism,
                   description  AS description,
                   requires_action AS requiresAction,
                   depth        AS depth
              FROM reach
            """, nativeQuery = true)
    List<InteractionPath> findReachableWithin(@Param("drugIds") Collection<Long> drugIds,
                                              @Param("maxDepth") int maxDepth);

    /** 原生查询的投影接口，避免为一条只读查询再造一个实体 */
    interface InteractionPath {
        Long getFromDrugId();

        Long getToDrugId();

        String getSeverity();

        String getMechanism();

        String getDescription();

        Boolean getRequiresAction();

        Integer getDepth();
    }
}
