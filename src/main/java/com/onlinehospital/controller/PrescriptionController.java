package com.onlinehospital.controller;

import com.onlinehospital.common.Result;
import com.onlinehospital.domain.entity.Prescription;
import com.onlinehospital.domain.entity.PrescriptionItem;
import com.onlinehospital.domain.enums.UserRole;
import com.onlinehospital.security.CurrentUserHolder;
import com.onlinehospital.security.RateLimit;
import com.onlinehospital.security.RequireRole;
import com.onlinehospital.service.prescription.PrescriptionService;
import com.onlinehospital.service.review.PrescriptionReviewService;
import com.onlinehospital.service.review.ReviewDimensionResult;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/**
 * 处方闭环：医生开方 → 审方（本地维度并行，必要时加语义维度）→ （药师重审 / 发药）。
 *
 * 开方接口是**同步返回审方结论**的：医生要知道结论才能决定下一步（改方还是结束问诊）。
 * 这个选择让请求线程在事务里等审方跑完，代价记在 {@link PrescriptionService} 的类注释里。
 */
@RestController
@RequestMapping("/api/prescriptions")
public class PrescriptionController {

    private final PrescriptionService prescriptionService;

    public PrescriptionController(PrescriptionService prescriptionService) {
        this.prescriptionService = prescriptionService;
    }

    /** 一条明细。剂量与用法在这里是必填的 —— 缺了它们各维度全部无从下手。 */
    public record ItemRequest(@NotNull Long drugId,
                              @NotNull @Positive BigDecimal dosage,
                              String dosageUnit,
                              @NotBlank String frequency,
                              @NotNull @Positive Integer timesPerDay,
                              @NotNull @Positive Integer durationDays,
                              @NotBlank String route,
                              @NotNull @Positive Integer quantity) {
    }

    public record IssueRequest(@NotNull Long consultationId,
                               @NotEmpty @Valid List<ItemRequest> items) {
    }

    public record PrescriptionView(Long id,
                                   Long consultationId,
                                   Long doctorId,
                                   Long patientId,
                                   String prescriptionNo,
                                   String status,
                                   String riskLevel,
                                   String reviewSummary,
                                   LocalDateTime createdAt,
                                   LocalDateTime updatedAt) {

        static PrescriptionView of(Prescription p) {
            return new PrescriptionView(p.getId(),
                    p.getConsultationId(),
                    p.getDoctorId(),
                    p.getPatientId(),
                    p.getPrescriptionNo(),
                    p.getStatus().name(),
                    p.getRiskLevel() == null ? null : p.getRiskLevel().name(),
                    p.getReviewSummary(),
                    p.getCreatedAt(),
                    p.getUpdatedAt());
        }
    }

    public record ItemView(Long id,
                           Long drugId,
                           BigDecimal dosage,
                           String dosageUnit,
                           String frequency,
                           Integer timesPerDay,
                           Integer durationDays,
                           String route,
                           Integer quantity) {

        static ItemView of(PrescriptionItem i) {
            return new ItemView(i.getId(),
                    i.getDrugId(),
                    i.getDosage(),
                    i.getDosageUnit(),
                    i.getFrequency(),
                    i.getTimesPerDay(),
                    i.getDurationDays(),
                    i.getRoute(),
                    i.getQuantity());
        }
    }

    public record DimensionView(String dimension,
                                String verdict,
                                int score,
                                List<Map<String, Object>> detail,
                                long latencyMs) {

        static DimensionView of(ReviewDimensionResult r) {
            return new DimensionView(r.dimension().name(),
                    r.verdict().name(),
                    r.score(),
                    r.detail(),
                    r.latencyMs());
        }
    }

    /** 审方结论。{@code status} 是处方落库后的状态，可能与提交前相同（有维度 ERROR 时留在待审）。 */
    public record ReviewView(Long prescriptionId,
                             String status,
                             String riskLevel,
                             String summary,
                             List<DimensionView> dimensions,
                             long totalLatencyMs,
                             boolean statusChanged) {

        static ReviewView of(PrescriptionReviewService.ReviewOutcome o) {
            return new ReviewView(o.prescriptionId(),
                    o.status().name(),
                    o.riskLevel() == null ? null : o.riskLevel().name(),
                    o.summary(),
                    o.dimensions().stream().map(DimensionView::of).toList(),
                    o.totalLatencyMs(),
                    o.statusChanged());
        }
    }

    /** 处方详情：处方本体 + 明细。 */
    public record PrescriptionDetailView(PrescriptionView prescription, List<ItemView> items) {
    }

    /** 开方结果：处方 + 这一次的审方结论。 */
    public record IssueView(PrescriptionView prescription,
                            ReviewView review,
                            List<ItemView> items) {
    }

    /**
     * 医生开方。
     *
     * 明细随请求体一次给全，没有「先建空处方再逐条加药」的两段式 ——
     * 审方是对整张方子跑的，中间态（一张只有两味药、还差第三味的处方）
     * 若被别的路径读到就会得到一个看起来正常的错误结论。
     */
    @PostMapping
    @RequireRole(UserRole.DOCTOR)
    @RateLimit(usage = "rx:issue", capacity = 5, refillPerSecond = 0.5)
    public Result<IssueView> issue(@Valid @RequestBody IssueRequest request) {
        PrescriptionService.IssueResult result = prescriptionService.issue(
                request.consultationId(),
                CurrentUserHolder.require(),
                request.items().stream()
                        .map(i -> new PrescriptionService.ItemCommand(i.drugId(),
                                i.dosage(), i.dosageUnit(), i.frequency(), i.timesPerDay(),
                                i.durationDays(), i.route(), i.quantity()))
                        .toList());
        return Result.ok(new IssueView(
                PrescriptionView.of(result.prescription()),
                ReviewView.of(result.review()),
                prescriptionService.itemsOf(result.prescription().getId()).stream()
                        .map(ItemView::of)
                        .toList()));
    }

    /** 药师的待审队列。 */
    @GetMapping("/pending")
    @RequireRole(UserRole.PHARMACIST)
    public Result<List<PrescriptionView>> pending() {
        return Result.ok(prescriptionService.pendingForReview().stream()
                .map(PrescriptionView::of)
                .toList());
    }

    @GetMapping("/{id}")
    @RequireRole
    public Result<PrescriptionDetailView> detail(@PathVariable Long id) {
        Prescription prescription = prescriptionService.requireVisible(id, CurrentUserHolder.require());
        return Result.ok(new PrescriptionDetailView(
                PrescriptionView.of(prescription),
                prescriptionService.itemsOf(id).stream().map(ItemView::of).toList()));
    }

    /** 药师发起（或重跑）审方。 */
    @PostMapping("/{id}/review")
    @RequireRole(UserRole.PHARMACIST)
    public Result<ReviewView> review(@PathVariable Long id) {
        return Result.ok(ReviewView.of(
                prescriptionService.review(id, CurrentUserHolder.require())));
    }

    /**
     * 发药。这是药师这一侧真正的终态动作 —— 机器能审，但药必须有人签字才出库。
     */
    @PostMapping("/{id}/dispense")
    @RequireRole(UserRole.PHARMACIST)
    public Result<PrescriptionDetailView> dispense(@PathVariable Long id) {
        Prescription prescription = prescriptionService.dispense(id, CurrentUserHolder.require());
        return Result.ok(new PrescriptionDetailView(
                PrescriptionView.of(prescription),
                prescriptionService.itemsOf(id).stream().map(ItemView::of).toList()));
    }

    /** 一次问诊开过的所有处方。医生看历史方、患者看自己拿了什么药，都走这里。 */
    @GetMapping("/consultation/{consultationId}")
    @RequireRole
    public Result<List<PrescriptionView>> byConsultation(@PathVariable Long consultationId) {
        return Result.ok(prescriptionService.byConsultation(consultationId, CurrentUserHolder.require())
                .stream()
                .map(PrescriptionView::of)
                .toList());
    }
}
