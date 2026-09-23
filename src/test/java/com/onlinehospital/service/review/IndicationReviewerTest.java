package com.onlinehospital.service.review;

import com.onlinehospital.domain.entity.Drug;
import com.onlinehospital.domain.entity.Prescription;
import com.onlinehospital.domain.entity.PrescriptionItem;
import com.onlinehospital.domain.enums.ReviewVerdict;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 适应症维度。
 *
 * 两条要钉住的性质：
 *   1. 禁忌关键词命中而 verdict 字段缺失或写错 → 一律 BLOCK（代价不对称）
 *   2. 没有主诉时不能 PASS —— PASS 会让「没核对」和「核对过没冲突」看起来一样
 */
class IndicationReviewerTest {

    private final IndicationReviewer reviewer = new IndicationReviewer();

    @Test
    @DisplayName("命中禁忌 → BLOCK，明细里带上是哪个关键词命中的")
    void contraindicationHitBlocks() {
        Drug drug = drug("阿司匹林", List.of(Map.of("keyword", "胃溃疡", "verdict", "BLOCK", "note", "可致消化道出血")));

        ReviewDimensionResult result = review(drug, "患者有胃溃疡病史，近日腹痛");

        assertThat(result.verdict()).isEqualTo(ReviewVerdict.BLOCK);
        assertThat(result.score()).isEqualTo(100);
        assertThat(result.detail().get(0))
                .containsEntry("keyword", "胃溃疡")
                .containsEntry("drugName", "阿司匹林");
    }

    @Test
    @DisplayName("禁忌表里没写 verdict → 当 BLOCK，不当下通过")
    void missingVerdictDefaultsToBlock() {
        Drug drug = drug("阿司匹林", List.of(Map.of("keyword", "胃溃疡")));

        assertThat(review(drug, "胃溃疡病史").verdict()).isEqualTo(ReviewVerdict.BLOCK);
    }

    @Test
    @DisplayName("verdict 写成无法识别的值 → 当 BLOCK")
    void unrecognizedVerdictDefaultsToBlock() {
        Drug drug = drug("阿司匹林", List.of(Map.of("keyword", "胃溃疡", "verdict", "HIGH")));

        assertThat(review(drug, "胃溃疡病史").verdict()).isEqualTo(ReviewVerdict.BLOCK);
    }

    @Test
    @DisplayName("verdict 写成小写 warn → 认成 WARN（大小写不该改变语义）")
    void verdictIsCaseInsensitive() {
        Drug drug = drug("阿司匹林", List.of(Map.of("keyword", "胃溃疡", "verdict", "warn")));

        assertThat(review(drug, "胃溃疡病史").verdict()).isEqualTo(ReviewVerdict.WARN);
    }

    @Test
    @DisplayName("关键词不在主诉里 → PASS，且明细写明「未登记禁忌症」之外的正常情况")
    void noHitPasses() {
        Drug drug = drug("阿司匹林", List.of(Map.of("keyword", "胃溃疡", "verdict", "BLOCK")));

        ReviewDimensionResult result = review(drug, "发热三天，咽痛");

        assertThat(result.verdict()).isEqualTo(ReviewVerdict.PASS);
        assertThat(result.detail()).isEmpty();
    }

    @Test
    @DisplayName("禁忌表为空数组 → PASS（该列 NOT NULL，空数组是「明确登记为无禁忌」）")
    void emptyContraindicationsPasses() {
        ReviewDimensionResult result = review(drug("阿司匹林", List.of()), "胃溃疡病史");

        assertThat(result.verdict()).isEqualTo(ReviewVerdict.PASS);
        assertThat(String.valueOf(result.detail().get(0).get("note"))).contains("未登记禁忌症");
    }

    @Test
    @DisplayName("没有主诉 → WARN，绝不当 PASS")
    void missingChiefComplaintWarns() {
        ReviewDimensionResult nullComplaint = review(drug("阿司匹林", List.of()), null);
        ReviewDimensionResult blankComplaint = review(drug("阿司匹林", List.of()), "   ");

        assertThat(nullComplaint.verdict()).isEqualTo(ReviewVerdict.WARN);
        assertThat(blankComplaint.verdict()).isEqualTo(ReviewVerdict.WARN);
        assertThat(String.valueOf(nullComplaint.detail().get(0).get("note"))).contains("无主诉");
    }

    @Test
    @DisplayName("多个药品各自命中 → 只取最坏结论，明细逐条留")
    void multipleDrugsAggregateToTheWorst() {
        Drug blocker = drug("阿司匹林", List.of(Map.of("keyword", "胃溃疡", "verdict", "BLOCK")));
        blocker.setId(1L);
        Drug warner = drug("布洛芬", List.of(Map.of("keyword", "哮喘", "verdict", "WARN")));
        warner.setId(2L);

        ReviewDimensionResult result = review(List.of(blocker, warner), "胃溃疡病史，伴哮喘");

        assertThat(result.verdict()).isEqualTo(ReviewVerdict.BLOCK);
        assertThat(result.detail()).hasSize(2);
    }

    @Test
    @DisplayName("关键词是空串不参与匹配 —— 空串包含于任何字符串，会把所有药都判成禁忌")
    void emptyKeywordIsIgnored() {
        Drug drug = drug("阿司匹林", List.of(Map.of("keyword", "", "verdict", "BLOCK")));

        assertThat(review(drug, "发热").verdict()).isEqualTo(ReviewVerdict.PASS);
    }

    @Test
    @DisplayName("药品查不到 → WARN")
    void unknownDrugWarns() {
        PrescriptionItem item = new PrescriptionItem();
        item.setDrugId(999L);
        ReviewContext context = new ReviewContext(new Prescription(), List.of(item), Map.of(), "头痛");

        assertThat(reviewer.review(context).verdict()).isEqualTo(ReviewVerdict.WARN);
    }

    private ReviewDimensionResult review(Drug drug, String complaint) {
        return review(List.of(drug), complaint);
    }

    private ReviewDimensionResult review(List<Drug> drugs, String complaint) {
        List<PrescriptionItem> items = drugs.stream().map(d -> {
            PrescriptionItem item = new PrescriptionItem();
            item.setDrugId(d.getId());
            item.setDosage(new BigDecimal("1.000"));
            return item;
        }).toList();
        Map<Long, Drug> byId = drugs.stream().collect(java.util.stream.Collectors.toMap(Drug::getId, d -> d));
        return reviewer.review(new ReviewContext(new Prescription(), items, byId, complaint));
    }

    private static Drug drug(String name, List<Map<String, Object>> contraindications) {
        Drug drug = new Drug();
        drug.setId(1L);
        drug.setName(name);
        drug.setCode("D1");
        drug.setGenericName(name);
        drug.setCategory("解热镇痛");
        drug.setSpec("100mg");
        drug.setContraindications(contraindications);
        return drug;
    }
}
