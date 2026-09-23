package com.onlinehospital.service.review;

import com.onlinehospital.domain.entity.Drug;
import com.onlinehospital.domain.entity.DrugInteraction;
import com.onlinehospital.domain.entity.Prescription;
import com.onlinehospital.domain.entity.PrescriptionItem;
import com.onlinehospital.domain.enums.InteractionSeverity;
import com.onlinehospital.domain.enums.ReviewDimension;
import com.onlinehospital.domain.enums.ReviewVerdict;
import com.onlinehospital.repository.DrugInteractionRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.*;

/**
 * 相互作用维度。
 *
 * 最要紧的一条边界：**直接边决定结论，多跳路径只是提示**。
 * 传导路径的临床证据强度远弱于直接相互作用，拿它阻断会大面积误伤 ——
 * 而「多跳也能阻断」看起来更安全，很容易在实现时被顺手加上去。
 */
@ExtendWith(MockitoExtension.class)
class InteractionReviewerTest {

    @Mock
    private DrugInteractionRepository interactionRepository;

    private InteractionReviewer reviewer;

    @BeforeEach
    void setUp() {
        reviewer = new InteractionReviewer(interactionRepository, 2);
        // 默认没有任何传导路径，需要时用例自己覆盖
        lenient().when(interactionRepository.findReachableWithin(anyCollection(), anyInt())).thenReturn(List.of());
    }

    @Test
    @DisplayName("单药处方：无相互作用可查，仍然落一行 PASS")
    void singleDrugStillProducesARow() {
        ReviewDimensionResult result = reviewer.review(context(List.of(drug(1L, "阿司匹林"))));

        assertThat(result.verdict()).isEqualTo(ReviewVerdict.PASS);
        assertThat(result.dimension()).isEqualTo(ReviewDimension.INTERACTION);
        // 一行都不落的话，读侧分不清「没冲突」和「这个维度没跑」
        assertThat(result.detail()).hasSize(1);
        verify(interactionRepository, never()).findWithin(anyCollection());
    }

    @Test
    @DisplayName("没有任何边 → PASS")
    void noEdgesPasses() {
        when(interactionRepository.findWithin(anyCollection())).thenReturn(List.of());

        assertThat(reviewer.review(context(List.of(drug(1L, "A"), drug(2L, "B")))).verdict())
                .isEqualTo(ReviewVerdict.PASS);
    }

    @Test
    @DisplayName("直接边严重度决定结论：MINOR→PASS / MODERATE→WARN / MAJOR→BLOCK")
    void directEdgeSeverityMapsToVerdict() {
        assertThat(verdictWith(InteractionSeverity.MINOR)).isEqualTo(ReviewVerdict.PASS);
        assertThat(verdictWith(InteractionSeverity.MODERATE)).isEqualTo(ReviewVerdict.WARN);
        assertThat(verdictWith(InteractionSeverity.MAJOR)).isEqualTo(ReviewVerdict.BLOCK);
        assertThat(verdictWith(InteractionSeverity.CONTRAINDICATED)).isEqualTo(ReviewVerdict.BLOCK);
    }

    @Test
    @DisplayName("多条边取最坏的那条，且全部进明细")
    void worstEdgeWinsAndAllEdgesAreReported() {
        when(interactionRepository.findWithin(anyCollection())).thenReturn(List.of(
                edge(1L, 2L, InteractionSeverity.MINOR),
                edge(2L, 3L, InteractionSeverity.MAJOR),
                edge(1L, 3L, InteractionSeverity.MODERATE)));

        ReviewDimensionResult result = reviewer.review(context(List.of(drug(1L, "A"), drug(2L, "B"), drug(3L, "C"))));

        assertThat(result.verdict()).isEqualTo(ReviewVerdict.BLOCK);
        assertThat(result.score()).isEqualTo(80);
        assertThat(result.detail()).hasSize(3);
        assertThat(result.detail()).allSatisfy(d -> assertThat(d).containsEntry("direct", true));
    }

    @Test
    @DisplayName("CONTRAINDICATED 记满分")
    void contraindicatedScoresFull() {
        when(interactionRepository.findWithin(anyCollection()))
                .thenReturn(List.of(edge(1L, 2L, InteractionSeverity.CONTRAINDICATED)));

        ReviewDimensionResult result = reviewer.review(context(List.of(drug(1L, "A"), drug(2L, "B"))));

        assertThat(result.score()).isEqualTo(100);
    }

    @Test
    @DisplayName("明细带上「谁影响谁」而不是去重成「这两个药有冲突」")
    void detailKeepsDirection() {
        when(interactionRepository.findWithin(anyCollection())).thenReturn(List.of(
                edge(1L, 2L, InteractionSeverity.MAJOR)));

        Map<String, Object> hit = reviewer.review(context(List.of(drug(1L, "阿司匹林"), drug(2L, "华法林"))))
                .detail().get(0);

        // 临床上该换掉的通常是底物那一侧，方向丢了就没法给建议
        assertThat(hit).containsEntry("fromDrugName", "阿司匹林").containsEntry("toDrugName", "华法林");
        assertThat(hit).containsEntry("mechanism", "CYP2C9");
    }

    @Test
    @DisplayName("多跳传导只进明细、不改结论 —— 两跳的 MODERATE 不该把处方从 PASS 拉成 WARN")
    void transitivePathsDoNotChangeTheVerdict() {
        when(interactionRepository.findWithin(anyCollection())).thenReturn(List.of());
        when(interactionRepository.findReachableWithin(anyCollection(), anyInt())).thenReturn(List.of(
                path(1L, 3L, "MODERATE", 2)));

        ReviewDimensionResult result = reviewer.review(context(List.of(drug(1L, "A"), drug(2L, "B"), drug(3L, "C"))));

        assertThat(result.verdict()).isEqualTo(ReviewVerdict.PASS);
        assertThat(result.detail()).hasSize(1);
        assertThat(result.detail().get(0)).containsEntry("direct", false).containsEntry("depth", 2);
    }

    @Test
    @DisplayName("传导查询里 depth=1 的那批被丢掉 —— 它们与直接边重复")
    void depthOnePathsAreDeduplicated() {
        when(interactionRepository.findWithin(anyCollection()))
                .thenReturn(List.of(edge(1L, 2L, InteractionSeverity.MAJOR)));
        when(interactionRepository.findReachableWithin(anyCollection(), anyInt())).thenReturn(List.of(
                path(1L, 2L, "MAJOR", 1),
                path(1L, 3L, "MINOR", 2)));

        ReviewDimensionResult result = reviewer.review(context(List.of(drug(1L, "A"), drug(2L, "B"), drug(3L, "C"))));

        // 一跳那条已经在直接边里了，重复出现会让药师以为有两条独立冲突
        assertThat(result.detail()).hasSize(2);
        assertThat(result.detail().stream().filter(d -> Boolean.TRUE.equals(d.get("direct")))).hasSize(1);
    }

    @Test
    @DisplayName("传导路径 depth 为 null 时不炸，跳过即可")
    void nullDepthIsSkipped() {
        when(interactionRepository.findWithin(anyCollection())).thenReturn(List.of());
        when(interactionRepository.findReachableWithin(anyCollection(), anyInt())).thenReturn(List.of(
                path(1L, 3L, "MINOR", null)));

        assertThat(reviewer.review(context(List.of(drug(1L, "A"), drug(2L, "B")))).detail()).isEmpty();
    }

    private ReviewVerdict verdictWith(InteractionSeverity severity) {
        when(interactionRepository.findWithin(anyCollection())).thenReturn(List.of(edge(1L, 2L, severity)));
        return reviewer.review(context(List.of(drug(1L, "A"), drug(2L, "B")))).verdict();
    }

    private static ReviewContext context(List<Drug> drugs) {
        Prescription prescription = new Prescription();
        prescription.setId(7L);
        List<PrescriptionItem> items = drugs.stream().map(d -> {
            PrescriptionItem item = new PrescriptionItem();
            item.setDrugId(d.getId());
            item.setDosage(new BigDecimal("1.000"));
            item.setTimesPerDay(1);
            return item;
        }).toList();
        return new ReviewContext(prescription, items,
                drugs.stream().collect(java.util.stream.Collectors.toMap(Drug::getId, d -> d)),
                "头痛");
    }

    private static Drug drug(Long id, String name) {
        Drug drug = new Drug();
        drug.setId(id);
        drug.setName(name);
        drug.setCode("D" + id);
        drug.setGenericName(name);
        drug.setCategory("测试");
        drug.setSpec("10mg");
        drug.setContraindications(List.of());
        return drug;
    }

    private static DrugInteraction edge(Long from, Long to, InteractionSeverity severity) {
        DrugInteraction edge = new DrugInteraction();
        edge.setFromDrugId(from);
        edge.setToDrugId(to);
        edge.setSeverity(severity);
        edge.setMechanism("CYP2C9");
        edge.setDescription("出血风险升高");
        edge.setRequiresAction(severity.requiresAction());
        return edge;
    }

    private static DrugInteractionRepository.InteractionPath path(Long from, Long to, String severity, Integer depth) {
        return new DrugInteractionRepository.InteractionPath() {
            @Override
            public Long getFromDrugId() {
                return from;
            }

            @Override
            public Long getToDrugId() {
                return to;
            }

            @Override
            public String getSeverity() {
                return severity;
            }

            @Override
            public String getMechanism() {
                return "CYP3A4";
            }

            @Override
            public String getDescription() {
                return "经代谢环节传导";
            }

            @Override
            public Boolean getRequiresAction() {
                return false;
            }

            @Override
            public Integer getDepth() {
                return depth;
            }
        };
    }
}
