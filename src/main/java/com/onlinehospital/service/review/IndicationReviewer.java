package com.onlinehospital.service.review;

import com.onlinehospital.domain.entity.Drug;
import com.onlinehospital.domain.enums.ReviewDimension;
import com.onlinehospital.domain.enums.ReviewVerdict;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 适应症维度：处方里每个药的禁忌关键词 vs 本次问诊的主诉。
 *
 * <b>禁忌表的结构</b>（{@code drug.contraindications}，JSON 数组）：
 * <pre>
 * [{"keyword": "胃溃疡", "verdict": "BLOCK", "note": "可致消化道出血"}]
 * </pre>
 * 该列是 NOT NULL，所以空数组是「明确登记为无禁忌」，不是「没配」——
 * 这条边界决定了空数组记 PASS 而不是 WARN。
 *
 * <b>verdict 缺失或写错一律当 BLOCK。</b>与事件回放里 REVIEW_DONE 的处理同一个理由：
 * 判重了只是让药师多看一眼，判轻了是把一个已知禁忌放行，两者代价不对称。
 *
 * <b>匹配方式是最朴素的子串包含</b>，没有做同义词/否定式/程度词。
 * 说清楚免得被追问打穿：「胃溃疡病史阴性」这种带否定的主诉会被误命中。
 * 换成规则或模型之前，这里就是纯字符串包含。
 */
@Component
public class IndicationReviewer implements DimensionReviewer {

    @Override
    public ReviewDimension dimension() {
        return ReviewDimension.INDICATION;
    }

    @Override
    public ReviewDimensionResult review(ReviewContext context) {
        long startedAt = System.currentTimeMillis();
        List<Map<String, Object>> detail = new ArrayList<>();
        String complaint = context.chiefComplaint() == null ? "" : context.chiefComplaint().trim();

        if (complaint.isEmpty()) {
            // 没有主诉就没有比对基准。记 WARN 而不是 PASS：
            // PASS 会让「没核对」和「核对过没冲突」在库外看起来一模一样。
            return new ReviewDimensionResult(ReviewDimension.INDICATION, ReviewVerdict.WARN, 20,
                    List.of(Map.of("note", "本次问诊无主诉，适应症与禁忌无法核对")),
                    System.currentTimeMillis() - startedAt);
        }

        ReviewVerdict worst = ReviewVerdict.PASS;
        int worstScore = 0;

        for (Long drugId : context.drugIds()) {
            Drug drug = context.drugs().get(drugId);
            if (drug == null) {
                worst = worse(worst, ReviewVerdict.WARN);
                worstScore = Math.max(worstScore, 20);
                detail.add(Map.of("drugId", drugId, "note", "药品信息缺失，无法核对禁忌"));
                continue;
            }

            List<Map<String, Object>> contraindications = drug.getContraindications();
            if (contraindications == null || contraindications.isEmpty()) {
                detail.add(Map.of("drugId", drugId, "drugName", drug.getName(), "note", "未登记禁忌症"));
                continue;
            }

            for (Map<String, Object> entry : contraindications) {
                Object rawKeyword = entry.get("keyword");
                String keyword = rawKeyword == null ? "" : String.valueOf(rawKeyword).trim();
                if (keyword.isEmpty() || !complaint.contains(keyword)) {
                    continue;
                }

                ReviewVerdict verdict = parseVerdict(entry.get("verdict"));
                worst = worse(worst, verdict);
                worstScore = Math.max(worstScore, verdict == ReviewVerdict.BLOCK ? 100 : 40);

                Map<String, Object> hit = new HashMap<>();
                hit.put("drugId", drugId);
                hit.put("drugName", drug.getName());
                hit.put("keyword", keyword);
                hit.put("complaint", complaint);
                hit.put("verdict", verdict.name());
                hit.put("note", entry.get("note"));
                detail.add(hit);
            }
        }

        return new ReviewDimensionResult(ReviewDimension.INDICATION, worst, worstScore, detail,
                System.currentTimeMillis() - startedAt);
    }

    private static ReviewVerdict parseVerdict(Object raw) {
        if (raw == null) {
            return ReviewVerdict.BLOCK;
        }
        try {
            return ReviewVerdict.valueOf(String.valueOf(raw).trim().toUpperCase());
        } catch (IllegalArgumentException ex) {
            // 写错了也当 BLOCK，同「缺失当 BLOCK」的理由
            return ReviewVerdict.BLOCK;
        }
    }

    private static ReviewVerdict worse(ReviewVerdict a, ReviewVerdict b) {
        return a.ordinal() >= b.ordinal() ? a : b;
    }
}
