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
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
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
 *
 * <b>{@link #image} 是全仓唯一一个不返回 {@code Result} 的接口，这是刻意的。</b>
 * 「控制器一律返回 {@code Result<T>}」这条约定（见 {@code Result} 的类注释）针对的是
 * **业务结果**：一个 JSON 信封里放 {@code code/message/data}，客户端统一拆包。
 * 而这个接口的产物是**图片字节本身**，它的正确性体现在
 * {@code Content-Type} 与响应体上，不在 {@code data} 字段里。
 * 塞进信封只有两种做法，两种都更差：base64 会把 5MB 的图撑成约 6.7MB
 * （每 3 字节变 4 字符，再加 JSON 转义），而把字节数组当 {@code data} 放进去
 * 是让 Jackson 默认按 base64 编码 —— 结果一样，只是看不出来。
 * 所以这里用 {@link ResponseEntity}，把 {@code Content-Type} 交给响应头这个它本来该在的地方。
 * <b>除这一个之外，不允许再出现第二个。</b> 加第二个之前先问：它返回的到底是什么。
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

    /**
     * 回读当时上传的那张图片。
     *
     * <p>上传接口把字节写进了存储目录、库里只留一个 {@code image_ref}，
     * 在此之前**没有任何接口能把图读回来** —— 医生看到的永远只有识别出来的文字，
     * 而「模型认错了」和「患者拍糊了」是两种完全不同的结论，只有原图能分辨。
     *
     * <p>权限与 {@code GET /api/prescriptions/ocr/{id}} 完全一致（服务层复用同一个
     * {@code requireVisible}）。图片比识别结果更敏感 —— 一张处方照片上有患者姓名、
     * 诊断、全部用药 —— 所以这里不新增任何「因为只是张图」的放宽。
     *
     * <p>{@code Content-Type} 由服务层按**字节内容**嗅探得出，不取客户端的
     * {@code Accept}，也不看 {@code image_ref} 的后缀。
     *
     * <p>{@code Cache-Control} 必须是 {@code private}：这个 URL 里只有一个自增 id，
     * 任何共享缓存（公司代理、CDN）按 URL 缓存之后，A 患者的处方照片会被发给 B 患者。
     * {@code private} 把缓存限制在浏览器本地，配合 {@code no-store} 也不用 ——
     * 加一小时的上限是为了让医生来回翻记录时不用反复拉同一张图。
     */
    @GetMapping("/{id}/image")
    @RequireRole
    public ResponseEntity<byte[]> image(@PathVariable Long id) {
        PrescriptionOcrService.StoredImage image = ocrService.findImage(id, CurrentUserHolder.require());
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(image.mediaType()))
                .header(HttpHeaders.CACHE_CONTROL, "private, max-age=3600")
                .body(image.bytes());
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
