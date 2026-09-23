package com.onlinehospital.service.review;

import com.onlinehospital.domain.entity.DrugInteraction;
import com.onlinehospital.domain.enums.InteractionSeverity;
import com.onlinehospital.domain.enums.ReviewDimension;
import com.onlinehospital.domain.enums.ReviewVerdict;
import com.onlinehospital.repository.DrugInteractionRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 相互作用维度：查药品相互作用**有向图**。
 *
 * 两遍查询，用途完全不同，别混：
 *   - 直接边（{@code findWithin}）：决定 verdict。处方内任意一条边的严重度取最坏的那个。
 *   - 多跳可达（{@code findReachableWithin}）：只进明细标注「经 N 步传导」，**不参与判定**。
 *
 * 多跳为什么不阻断：酶抑制/诱导的传导路径临床证据强度远弱于直接相互作用，
 * 拿它阻断会大面积误伤。这条边界写在 {@link DrugInteractionRepository#findReachableWithin}
 * 的注释里，这里是它的唯一执行点。
 */
@Component
public class InteractionReviewer implements DimensionReviewer {

    private final DrugInteractionRepository interactionRepository;
    private final int maxDepth;

    public InteractionReviewer(DrugInteractionRepository interactionRepository,
                               @Value("${app.review.interaction.max-depth:2}") int maxDepth) {
        this.interactionRepository = interactionRepository;
        // 传导只是提示，深度给大了会顺着图一路扩散出去，最后每条处方都挂一堆无关路径
        this.maxDepth = maxDepth;
    }

    @Override
    public ReviewDimension dimension() {
        return ReviewDimension.INTERACTION;
    }

    @Override
    public ReviewDimensionResult review(ReviewContext context) {
        long startedAt = System.currentTimeMillis();
        List<Long> drugIds = context.drugIds();

        // 单药处方不存在「两两相互作用」。仍然要落一行 PASS 而不是跳过 ——
        // 一行都没有的话，读侧无法区分「没冲突」和「这个维度没跑」。
        if (drugIds.size() < 2) {
            return new ReviewDimensionResult(ReviewDimension.INTERACTION, ReviewVerdict.PASS, 0,
                    List.of(Map.of("note", "处方内不足两种药品，无相互作用可查")),
                    System.currentTimeMillis() - startedAt);
        }

        List<DrugInteraction> direct = interactionRepository.findWithin(drugIds);

        InteractionSeverity worst = direct.stream()
                .map(DrugInteraction::getSeverity)
                .max(java.util.Comparator.comparingInt(Enum::ordinal))
                .orElse(null);

        ReviewVerdict verdict = worst == null ? ReviewVerdict.PASS : worst.toVerdict();

        List<Map<String, Object>> detail = new ArrayList<>();
        for (DrugInteraction edge : direct) {
            Map<String, Object> hit = new HashMap<>();
            hit.put("direct", true);
            hit.put("depth", 1);
            hit.put("fromDrugId", edge.getFromDrugId());
            hit.put("fromDrugName", context.drugName(edge.getFromDrugId()));
            hit.put("toDrugId", edge.getToDrugId());
            hit.put("toDrugName", context.drugName(edge.getToDrugId()));
            hit.put("severity", edge.getSeverity().name());
            hit.put("mechanism", edge.getMechanism());
            hit.put("description", edge.getDescription());
            hit.put("requiresAction", edge.getRequiresAction());
            detail.add(hit);
        }

        // 传导路径：独立于上面那批，去掉与直接边重复的（一跳必然已被 findWithin 覆盖）
        for (DrugInteractionRepository.InteractionPath path : interactionRepository.findReachableWithin(drugIds, maxDepth)) {
            if (path.getDepth() == null || path.getDepth() <= 1) {
                continue;
            }
            Map<String, Object> trace = new HashMap<>();
            trace.put("direct", false);
            trace.put("depth", path.getDepth());
            trace.put("fromDrugId", path.getFromDrugId());
            trace.put("fromDrugName", context.drugName(path.getFromDrugId()));
            trace.put("toDrugId", path.getToDrugId());
            trace.put("toDrugName", context.drugName(path.getToDrugId()));
            trace.put("severity", path.getSeverity());
            trace.put("mechanism", path.getMechanism());
            trace.put("description", path.getDescription());
            detail.add(trace);
        }

        return new ReviewDimensionResult(ReviewDimension.INTERACTION, verdict, scoreOf(worst), detail,
                System.currentTimeMillis() - startedAt);
    }

    /**
     * 0–100 的风险分，只用于列表排序和展示。
     * **判定一律看 verdict，不看这个数** —— 分数是可调的口径，判定必须是稳定的。
     */
    private static int scoreOf(InteractionSeverity severity) {
        if (severity == null) {
            return 0;
        }
        return switch (severity) {
            case MINOR -> 10;
            case MODERATE -> 40;
            case MAJOR -> 80;
            case CONTRAINDICATED -> 100;
        };
    }
}
