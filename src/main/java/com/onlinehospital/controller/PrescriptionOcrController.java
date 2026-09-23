package com.onlinehospital.controller;

import com.onlinehospital.common.BizException;
import com.onlinehospital.common.ErrorCode;
import com.onlinehospital.common.Result;
import com.onlinehospital.domain.entity.Consultation;
import com.onlinehospital.domain.enums.UserRole;
import com.onlinehospital.security.CurrentUser;
import com.onlinehospital.security.CurrentUserHolder;
import com.onlinehospital.security.RateLimit;
import com.onlinehospital.security.RequireRole;
import com.onlinehospital.service.consultation.ConsultationService;
import com.onlinehospital.service.ocr.PrescriptionOcrService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/**
 * 处方图片识别入口。典型用法是复诊续方：患者把上一次的处方拍下来上传，
 * 识别结果由医生确认后转成新处方。
 *
 * <b>识别结果不落处方表。</b> 这个控制器只写 {@code prescription_ocr} 一份记录，
 * 不建处方、不改问诊状态。要开方得走 {@code POST /api/prescriptions} ——
 * 那一步有它自己的审方与权限，机器认出来的字不该绕过它们。
 *
 * <b>失败是失败的，不是空的。</b> 识别不出来时返回 {@link ErrorCode#OCR_FAILED}
 * （502），**不返回一个 {@code drugs: []} 的成功响应** —— 后者会被读成
 * 「这张方子上没有药」。这是本接口唯一一条不能改的行为约定。
 */
@RestController
@RequestMapping("/api/prescriptions/ocr")
public class PrescriptionOcrController {

    private final PrescriptionOcrService ocrService;
    private final ConsultationService consultationService;

    public PrescriptionOcrController(PrescriptionOcrService ocrService,
                                     ConsultationService consultationService) {
        this.ocrService = ocrService;
        this.consultationService = consultationService;
    }

    public record CandidateView(Long drugId, String name, String genericName, String spec) {

        static CandidateView of(PrescriptionOcrService.DrugCandidate candidate) {
            return new CandidateView(candidate.drugId(), candidate.name(), candidate.genericName(),
                    candidate.spec());
        }
    }

    public record DrugView(String name,
                           String spec,
                           BigDecimal dosage,
                           String dosageUnit,
                           Integer timesPerDay,
                           Integer durationDays,
                           String route,
                           Integer quantity,
                           Map<String, Object> unparsed,
                           Long matchedDrugId,
                           boolean ambiguous,
                           List<CandidateView> candidates) {

        static DrugView of(PrescriptionOcrService.RecognizedDrug drug) {
            return new DrugView(drug.name(), drug.spec(), drug.dosage(), drug.dosageUnit(),
                    drug.timesPerDay(), drug.durationDays(), drug.route(), drug.quantity(),
                    drug.unparsed(), drug.matchedDrugId(), drug.ambiguous(),
                    drug.candidates().stream().map(CandidateView::of).toList());
        }
    }

    /**
     * 一条识别记录。
     *
     * {@code status} 是 {@code PENDING/SUCCEEDED/FAILED}；本接口只在
     * {@code SUCCEEDED} 时返回 200，所以 POST 拿到的一定是 {@code SUCCEEDED}
     * （{@code reused=true} 时是命中了之前那条成功的记录），
     * 而 {@code GET} 可能返回一条 {@code FAILED} 的历史记录 —— 那种情况下
     * {@code drugs} 是空的，但 {@code errorMsg} 会说明为什么，
     * 两者必须一起看。{@code parseError} 非空又是第三种情况：读的时候解读不了。
     */
    public record OcrRecordView(Long id,
                                Long consultationId,
                                Long patientId,
                                String status,
                                boolean reused,
                                String diagnosis,
                                List<DrugView> drugs,
                                List<Map<String, Object>> unrecognized,
                                int unrecognizedTotal,
                                String rawText,
                                String model,
                                Integer latencyMs,
                                String errorMsg,
                                String parseError,
                                LocalDateTime createdAt) {

        static OcrRecordView of(PrescriptionOcrService.OcrView view, boolean reused) {
            return new OcrRecordView(view.id(), view.consultationId(), view.patientId(),
                    view.status().name(), reused, view.diagnosis(),
                    view.drugs().stream().map(DrugView::of).toList(),
                    view.unrecognized(), view.unrecognizedTotal(), view.rawText(), view.model(),
                    view.latencyMs(), view.errorMsg(), view.parseError(), view.createdAt());
        }
    }

    /**
     * 上传一张处方图片并识别。
     *
     * {@code consultationId} 可选：患者上传既往处方时没有问诊可挂。**一旦给了，就必须
     * 是调用者参与的那次问诊** —— 患者身份一律从身份或问诊推出，
     * 请求里没有 {@code patientId} 这个参数，这是刻意的：能传就一定能伪造。
     *
     * 限流按次算得比较紧（突发 3 次、持续 0.1/秒）：一次识别是一次付费的模型调用，
     * 而且它同步占用一个请求线程几秒。这个额度对「拍糊了重拍一次」够用，
     * 对脚本刷图不够用。
     */
    @PostMapping
    @RequireRole({UserRole.PATIENT, UserRole.DOCTOR})
    @RateLimit(usage = "ocr:recognize", capacity = 3, refillPerSecond = 0.1)
    public Result<OcrRecordView> recognize(@RequestParam("file") MultipartFile file,
                                           @RequestParam(value = "consultationId", required = false)
                                           Long consultationId) {
        if (file == null || file.isEmpty()) {
            throw new BizException(ErrorCode.BAD_REQUEST, "缺少处方图片");
        }
        CurrentUser actor = CurrentUserHolder.require();
        Long patientId = resolvePatientId(actor, consultationId);

        PrescriptionOcrService.OcrResult result = ocrService.recognize(patientId, consultationId, bytesOf(file));
        return Result.ok(OcrRecordView.of(result.view(), result.reused()));
    }

    /** 单条识别记录。用于识别失败之后回看模型到底说了什么。 */
    @GetMapping("/{id}")
    @RequireRole
    public Result<OcrRecordView> detail(@PathVariable Long id) {
        return Result.ok(OcrRecordView.of(ocrService.find(id, CurrentUserHolder.require()), false));
    }

    /** 某位患者的识别历史。 */
    @GetMapping("/patient/{patientId}")
    @RequireRole
    public Result<List<OcrRecordView>> history(@PathVariable Long patientId) {
        return Result.ok(ocrService.historyOf(patientId, CurrentUserHolder.require()).stream()
                .map(view -> OcrRecordView.of(view, false))
                .toList());
    }

    /**
     * 患者身份的唯一来源。
     *
     * 给了问诊就走问诊：{@code requireVisible} 已经把「是不是这次问诊的参与者」判完了
     * （患者→本人、医生→他接诊的那次、管理员→放行），所以这里不需要再判一次角色 ——
     * 重复判一次权限，就有两处会各自演化，而漏改其中一处这种 bug 不会有人发现。
     */
    private Long resolvePatientId(CurrentUser actor, Long consultationId) {
        if (consultationId != null) {
            Consultation consultation = consultationService.requireVisible(consultationId, actor);
            return consultation.getPatientId();
        }
        if (actor.is(UserRole.PATIENT)) {
            return actor.userId();
        }
        throw new BizException(ErrorCode.BAD_REQUEST,
                "医生上传时必须指定 consultationId：患者身份从问诊推出，不取请求里的值");
    }

    private static byte[] bytesOf(MultipartFile file) {
        try {
            return file.getBytes();
        } catch (IOException ex) {
            // 读上传流失败多半是连接断了，重传即可 —— 不该报成 500 让人去查服务端
            throw new BizException(ErrorCode.BAD_REQUEST, "读取上传的处方图片失败，请重试", ex);
        }
    }
}
