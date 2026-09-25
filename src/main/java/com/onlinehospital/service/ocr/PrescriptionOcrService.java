package com.onlinehospital.service.ocr;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.onlinehospital.ai.LlmClient;
import com.onlinehospital.ai.LlmUnavailableException;
import com.onlinehospital.common.BizException;
import com.onlinehospital.common.ErrorCode;
import com.onlinehospital.common.Hashes;
import com.onlinehospital.domain.entity.Consultation;
import com.onlinehospital.domain.entity.Drug;
import com.onlinehospital.domain.entity.PrescriptionOcr;
import com.onlinehospital.domain.enums.OcrStatus;
import com.onlinehospital.domain.enums.UserRole;
import com.onlinehospital.repository.ConsultationRepository;
import com.onlinehospital.repository.DrugRepository;
import com.onlinehospital.repository.PrescriptionOcrRepository;
import com.onlinehospital.security.CurrentUser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 处方图片识别（OCR）。
 *
 * <b>它只做一件事：把一张图片变成一份「模型说了什么」的记录。</b> 识别结果**不写任何处方表**，
 * 不自动开方、不自动对码入库 —— 它是给医生看的草稿，医生确认后才走
 * {@link com.onlinehospital.service.prescription.PrescriptionService#issue}。
 * 这条边界是本模块最重要的性质：OCR 是会看错字的，而一张开错的处方是发得出去的。
 *
 * <b>失败绝不降级成空结果。</b> 「模型没认出来」与「这张处方上没有药」在数据结构上
 * 都是 {@code drugs: []}，但后者在处方场景里不该存在。所以：
 * <ul>
 *   <li>模型输出里有一位 {@code readable} 明确区分「图不是处方/糊了」与「读出来了，没有药」；</li>
 *   <li>任何失败路径都抛 {@link BizException}（{@link ErrorCode#OCR_FAILED}），
 *       HTTP 层拿到的是一个错误，而不是一个显示「未识别到药品」的 200；</li>
 *   <li>失败记录里 {@code extracted} 可能非空，那是**模型的原始输出**、不是结果 ——
 *       取结果必须按 {@code status = SUCCEEDED} 过滤。</li>
 * </ul>
 *
 * <b>整个类里没有 {@code @Transactional}，这是刻意的。</b> 一次识别要占住模型往返几秒，
 * 把它包进一个事务里就是重复 {@code PrescriptionService.issue} 那个已知代价
 * （那边因为同步审方，连接持有上限已到 11.5s）。这里用 JPA 自己的短事务：
 * 写 PENDING 一行、写最终状态一行，各提交各的，模型调用期间**一个连接都不占**。
 *
 * <b>状态的语义因此定死：</b> {@code PENDING} 表示「这次尝试没有走完」（进程被杀、
 * 我们自己的代码抛了），{@code FAILED} 表示「走完了，结论是没成功」。卡在 PENDING 的行
 * 是一个可查的信号，而把它写成 FAILED 会把这个信号丢掉 —— 所以只有明确可归因的失败
 * （模型调用失败、输出不可解读、判定不可辨认）才落 FAILED，其余异常让 PENDING 留着。
 *
 * <b>对码在读取时算，不落库。</b> 药品字典会变，把某次对码结果冻在识别记录里，
 * 半年后就没人知道它是按哪一版字典对的。{@code extracted} 里存的始终是
 * 「模型说了什么」这一件事，对码是每次读时按当前字典现算的。
 */
@Service
public class PrescriptionOcrService {

    private static final Logger log = LoggerFactory.getLogger(PrescriptionOcrService.class);

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /**
     * 系统提示词。六条各自对应一件真实会出问题的事：
     * 第 1 条防「用医学常识改处方」，第 2 条防「补全」，第 3 条防合并/替换药名，
     * 第 4 条让数字能直接落库（否则只能进 {@code unparsed}），
     * 第 5 条是 fail-closed 的那一位，第 6 条省掉剥 markdown 围栏的活（{@code LlmJson} 仍会兜）。
     */
    static final String SYSTEM_PROMPT = """
            你是互联网医院的处方识别助手。你的输出会直接进入处方录入流程，请严格遵守：
            1. 只抄写图片上真实存在的内容。不要推断、不要补全，也不要用你的医学知识去"纠正"医生的写法 —— 即使你认为剂量写错了，也照原样抄。
            2. 任何看不清或图上没有的字段一律填 null，不要猜。空的字段会由医生补录，猜错的字段会变成一张假处方。
            3. 药名逐字抄写（含商品名、规格、剂型），不要替换成通用名，也不要把两味药合并成一条。
            4. 数字字段（dosage / timesPerDay / durationDays / quantity）必须是 JSON 数字，不要写成"每日三次"这类文字。
            5. 图片不是处方、或模糊到无法辨认时，返回 readable=false，并在 rawText 里用一句话说明原因。
            6. 只返回一个 JSON 对象，不要 markdown 围栏、不要解释文字，格式固定为：
            {"readable":true,"diagnosis":"临床诊断原文，没有则 null","rawText":"图片上全部文字的原样转写","drugs":[{"name":"药名","spec":null,"dosage":null,"dosageUnit":null,"timesPerDay":null,"durationDays":null,"route":null,"quantity":null}]}
            """;

    /**
     * 用户侧提示词。
     *
     * <b>里面没有任何临床信息 —— 没有主诉、没有患者年龄、没有既往处方。</b>
     * 两个理由，第二个更重要：① 少一次患者数据出域；② 提示词里没有任何可编的素材，
     * 模型想要「给出」一个药名就只能真的从图上读。把主诉填进去会让识别结果偏向
     * 该主诉的常用药，而那种偏差正好最难发现 —— 它读起来完全合理。
     */
    static final String USER_PROMPT = "请识别这张处方图片，只返回 JSON。";

    private static final int ERROR_MSG_MAX = 500;
    private static final int MODEL_MAX = 64;
    private static final int CANDIDATE_LIMIT = 3;
    private static final int EXCERPT_MAX = 200;

    private final LlmClient llmClient;
    private final PrescriptionOcrRepository ocrRepository;
    private final DrugRepository drugRepository;
    private final ConsultationRepository consultationRepository;
    private final LocalImageStore imageStore;
    private final long maxImageBytes;

    /**
     * 识别用的视觉模型，与审方用的文本模型分开。
     *
     * 落库时记的是**我们配置的这个名字**，不是响应体里回显的 —— 回显常被网关改写成
     * 带日期或带版本的别名（{@code qwen-vl-plus-2025-xx-xx}），那种值做统计口径时
     * 会把同一个模型拆成十几个。要查「当时用的是哪个」，看配置历史比看这一列可靠。
     */
    private final String ocrModel;

    public PrescriptionOcrService(LlmClient llmClient,
                                  PrescriptionOcrRepository ocrRepository,
                                  DrugRepository drugRepository,
                                  ConsultationRepository consultationRepository,
                                  LocalImageStore imageStore,
                                  @Value("${app.ocr.max-image-bytes:5242880}") long maxImageBytes,
                                  @Value("${app.ocr.model:qwen-vl-plus}") String ocrModel) {
        this.llmClient = llmClient;
        this.ocrRepository = ocrRepository;
        this.drugRepository = drugRepository;
        this.consultationRepository = consultationRepository;
        this.imageStore = imageStore;
        this.maxImageBytes = maxImageBytes;
        this.ocrModel = ocrModel;
    }

    /** 识别结果。{@code reused} 只对「这一次调用是不是命中了缓存」有意义。 */
    public record OcrResult(OcrView view, boolean reused) {
    }

    /**
     * 对外的识别视图。
     *
     * {@code parseError} 非空表示**库里那条记录的 payload 现在解读不了**（例如解析规则
     * 收紧之后读旧数据）—— 它不是「没有药」，客户端必须区分对待，所以单开一位。
     */
    public record OcrView(Long id,
                          Long consultationId,
                          Long patientId,
                          OcrStatus status,
                          String diagnosis,
                          List<RecognizedDrug> drugs,
                          List<Map<String, Object>> unrecognized,
                          int unrecognizedTotal,
                          String rawText,
                          String model,
                          Integer latencyMs,
                          String errorMsg,
                          String parseError,
                          LocalDateTime createdAt) {
    }

    /**
     * 一条识别出的药品，附带它和药品字典的关系。
     *
     * {@code matchedDrugId} 为空有两种完全不同的成因，靠 {@code ambiguous} 区分：
     * 没匹配上（需要人从 {@code candidates} 里选）与匹配到多条（需要人消歧）。
     * 合成一句「未匹配」会让前者被当成后者处理。
     */
    public record RecognizedDrug(String name,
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
                                 List<DrugCandidate> candidates) {
    }

    public record DrugCandidate(Long drugId, String name, String genericName, String spec) {
    }

    /**
     * 识别一张处方图片。
     *
     * {@code patientId} 由控制器从身份或问诊推出，**不接受请求体里的值** ——
     * 那是一个能让患者把图片挂到别人名下的越权口子。
     */
    public OcrResult recognize(Long patientId, Long consultationId, byte[] image) {
        ImageFormat format = requireSupportedImage(image);
        String sha256 = Hashes.sha256Hex(image);

        // 先落图、再落库。反过来的话，图片写失败会留下一条指向不存在文件的记录 ——
        // 而那种记录看上去是成功的。多出来的孤儿文件无害：内容寻址，重传即覆盖。
        String imageRef = imageStore.store(image, sha256, format);

        Optional<PrescriptionOcr> cached = ocrRepository
                .findFirstByPatientIdAndImageSha256AndStatusOrderByIdDesc(patientId, sha256, OcrStatus.SUCCEEDED);
        if (cached.isPresent()) {
            // 复用不写新行：这是一次读，不是一次识别。写一行 SUCCEEDED 会让
            // 「识别了多少张图」虚高，而且那行的 latency_ms 是 0 —— 一个无法解释的值。
            log.info("处方识别命中缓存 ocrId={} patientId={} sha256={}",
                    cached.get().getId(), patientId, sha256);
            return new OcrResult(viewOf(cached.get()), true);
        }

        PrescriptionOcr pending = ocrRepository.save(pendingRow(patientId, consultationId, imageRef, sha256));
        long startedAt = System.currentTimeMillis();

        JsonNode node;
        try {
            node = llmClient.chatJsonWithImage(SYSTEM_PROMPT, USER_PROMPT, image, format.mediaType(), ocrModel);
        } catch (LlmUnavailableException ex) {
            throw fail(pending, startedAt, null,
                    "模型调用失败（" + ex.reason() + "）：" + ex.getMessage());
        }

        OcrExtraction extraction;
        try {
            extraction = OcrExtraction.parse(node);
        } catch (OcrUnusableException ex) {
            throw fail(pending, startedAt, node,
                    "模型输出无法解读：" + ex.getMessage() + "；原文: " + excerpt(node));
        }
        if (!extraction.readable()) {
            throw fail(pending, startedAt, node,
                    "模型判定这张图不是可识别的处方：" + dash(extraction.rawText()));
        }

        pending.setStatus(OcrStatus.SUCCEEDED);
        pending.setLatencyMs(elapsed(startedAt));
        pending.setExtracted(rawExtracted(node));
        pending.setRawText(extraction.rawText());
        PrescriptionOcr succeeded = ocrRepository.save(pending);
        log.info("处方识别完成 ocrId={} patientId={} drugs={} unrecognized={} latencyMs={}",
                succeeded.getId(), patientId, extraction.drugs().size(), extraction.unrecognizedTotal(),
                succeeded.getLatencyMs());
        return new OcrResult(viewOf(reread(succeeded)), false);
    }

    /**
     * 回读一次，只为拿数据库生成的那几列。
     *
     * {@code created_at} 是 {@code insertable = false} + {@code DEFAULT CURRENT_TIMESTAMP(3)}，
     * 值由数据库填，Hibernate 不会把它读回内存 —— 不回读的话，POST 的响应里
     * {@code createdAt} 恒为 null，而库里明明有值。仓库里已有两处同一手法
     * （{@code PrescriptionService.issue} 的 {@code findById(saved.getId())}、
     * {@code ConsultationService} 的 {@code refresh}）。
     *
     * <b>读不到就用内存里那份，不抛异常。</b> 走到这里时模型已经跑完、行已经写成功，
     * 为了一个展示用的时间戳把一次成功的识别变成错误，是把代价放错了地方 ——
     * 但也不静默：留一条 WARN，让「刚写完的行读不到」这件事有人看得见。
     */
    private PrescriptionOcr reread(PrescriptionOcr saved) {
        return ocrRepository.findById(saved.getId()).orElseGet(() -> {
            log.warn("识别记录 {} 刚写完却读不到，本次响应里的时间戳会是 null", saved.getId());
            return saved;
        });
    }

    /** 单条识别记录。可见性与处方同一口径：患者本人、该问诊的医生、药师、管理员。 */
    public OcrView find(Long id, CurrentUser actor) {
        PrescriptionOcr row = ocrRepository.findById(id)
                .orElseThrow(() -> new BizException(ErrorCode.NOT_FOUND, "识别记录不存在"));
        requireVisible(row, actor);
        return viewOf(row);
    }

    /**
     * 回读原图的字节，以及按**内容**嗅探出的 mediaType。
     *
     * <p>可见性走的是和 {@link #find} 同一个 {@code requireVisible} —— 图片比元数据更敏感，
     * 元数据的可见性判断在这里一个字都不能松。
     *
     * <p>格式按内容判，不看 {@code image_ref} 的后缀：后缀是我们写入那一刻写的，
     * 它是**当时的结论**；而这些字节才是此刻唯一一直成立的事实。
     * 两者不一致时（有人手工往目录里放了文件）应当听字节的。
     *
     * <p>嗅不出格式说明存储目录里有一份不是本应用写进去的东西，这不该安静地
     * 降级成 {@code application/octet-stream} 发给浏览器 —— 那会让一份损坏的数据
     * 看起来只是一个下载而不是一个问题。
     */
    public StoredImage findImage(Long id, CurrentUser actor) {
        PrescriptionOcr row = ocrRepository.findById(id)
                .orElseThrow(() -> new BizException(ErrorCode.NOT_FOUND, "识别记录不存在"));
        requireVisible(row, actor);

        byte[] bytes = imageStore.read(row.getImageRef());
        ImageFormat format = ImageFormat.sniff(bytes).orElseThrow(() -> {
            log.error("识别记录 {} 的图片字节不属于任何受支持的格式，ref={}", id, row.getImageRef());
            return new BizException(ErrorCode.INTERNAL, "存储的图片格式无法识别");
        });
        return new StoredImage(bytes, format.mediaType());
    }

    /**
     * 一条可以原样发给客户端的图片。
     *
     * <p>{@code bytes} 是数组，所以这个 record 的 {@code equals} 是**引用比较**。
     * 它只在服务层与控制器之间传一次、从不进集合，所以没有实际影响 ——
     * 写在这里是防止哪天有人拿它当 Map 的键。
     */
    public record StoredImage(byte[] bytes, String mediaType) {
    }

    /** 某位患者的识别历史。只允许本人与药师/管理员看 —— 这里没有「按 id 传别人」的口子。 */
    public List<OcrView> historyOf(Long patientId, CurrentUser actor) {
        if (actor == null) {
            throw new BizException(ErrorCode.UNAUTHORIZED);
        }
        if (actor.is(UserRole.PATIENT) && !actor.userId().equals(patientId)) {
            throw new BizException(ErrorCode.NOT_FOUND, "识别记录不存在");
        }
        return ocrRepository.findByPatientIdOrderByCreatedAtDescIdDesc(patientId).stream()
                .map(this::viewOf)
                .toList();
    }

    // ---------------------------------------------------------------- 内部

    private PrescriptionOcr pendingRow(Long patientId, Long consultationId, String imageRef, String sha256) {
        PrescriptionOcr row = new PrescriptionOcr();
        row.setPatientId(patientId);
        row.setConsultationId(consultationId);
        row.setImageRef(imageRef);
        row.setImageSha256(sha256);
        row.setStatus(OcrStatus.PENDING);
        row.setModel(cap(ocrModel, MODEL_MAX));
        return row;
    }

    /**
     * 记一次失败并返回要抛的异常 —— 返回而不是直接抛，是为了让调用点写成
     * {@code throw fail(...)}，一眼能看出这条路径以失败结束。
     */
    private BizException fail(PrescriptionOcr row, long startedAt, JsonNode rawNode, String message) {
        row.setStatus(OcrStatus.FAILED);
        row.setLatencyMs(elapsed(startedAt));
        row.setErrorMsg(cap(message, ERROR_MSG_MAX));
        // 失败行也留模型的原话：它是判断「模型到底说了什么」的唯一依据。
        // 它不是结果 —— 见类注释里那条「取结果必须按 SUCCEEDED 过滤」。
        if (rawNode != null) {
            row.setExtracted(rawExtracted(rawNode));
            row.setRawText(cap(textOrNull(rawNode.path("rawText")), OcrExtraction.RAW_TEXT_MAX));
        }
        ocrRepository.save(row);
        log.warn("处方识别失败 ocrId={} patientId={} reason={}", row.getId(), row.getPatientId(), message);
        return new BizException(ErrorCode.OCR_FAILED, message);
    }

    private ImageFormat requireSupportedImage(byte[] image) {
        if (image == null || image.length == 0) {
            throw new BizException(ErrorCode.BAD_REQUEST, "处方图片为空");
        }
        if (image.length > maxImageBytes) {
            throw new BizException(ErrorCode.BAD_REQUEST,
                    "处方图片超过 " + (maxImageBytes / 1024 / 1024) + "MB 上限");
        }
        return ImageFormat.sniff(image).orElseThrow(() -> new BizException(ErrorCode.BAD_REQUEST,
                "只支持 PNG / JPEG / WEBP 格式的处方图片（按文件内容判定，不看文件名与 Content-Type）"));
    }

    private OcrView viewOf(PrescriptionOcr row) {
        OcrExtraction extraction = null;
        String parseError = null;
        if (row.getExtracted() != null) {
            try {
                extraction = OcrExtraction.parse(MAPPER.valueToTree(row.getExtracted()));
            } catch (OcrUnusableException ex) {
                // 存进去时是能解读的，现在读不出来了 —— 只可能是解析规则变了。
                // 按「没有药」返回是危险的，所以单开一位说清。
                parseError = cap(ex.getMessage(), ERROR_MSG_MAX);
                log.warn("识别记录 {} 的 extracted 用当前规则解读不了：{}", row.getId(), ex.getMessage());
            }
        }
        List<RecognizedDrug> drugs = extraction == null ? List.of() : matchDrugs(extraction.drugs());
        return new OcrView(row.getId(),
                row.getConsultationId(),
                row.getPatientId(),
                row.getStatus(),
                extraction == null ? null : extraction.diagnosis(),
                drugs,
                extraction == null ? List.of() : extraction.unrecognized(),
                extraction == null ? 0 : extraction.unrecognizedTotal(),
                row.getRawText(),
                row.getModel(),
                row.getLatencyMs(),
                row.getErrorMsg(),
                parseError,
                row.getCreatedAt());
    }

    /**
     * 把识别出的药名对上药品字典。
     *
     * <b>只做精确同名，不做模糊兜底。</b> 差一个剂型就是差一个药，而模糊匹配错的那一次
     * 长得和正确的那一次一模一样。对不上的把 {@code search} 的结果作为**候选给人看**，
     * 自动填进去的只有一个能确定的情形：恰好一条精确同名。
     */
    private List<RecognizedDrug> matchDrugs(List<OcrExtraction.Drug> drugs) {
        List<RecognizedDrug> matched = new ArrayList<>(drugs.size());
        for (OcrExtraction.Drug drug : drugs) {
            List<Drug> exact = drugRepository.matchExactName(drug.name());
            Long matchedDrugId = exact.size() == 1 ? exact.get(0).getId() : null;
            List<DrugCandidate> candidates;
            if (exact.size() > 1) {
                // 商品名与通用名分属两条记录：这是「无法自动判定」，不是「没匹配上」
                candidates = exact.stream().limit(CANDIDATE_LIMIT).map(PrescriptionOcrService::candidate).toList();
            } else if (exact.isEmpty()) {
                candidates = fuzzyCandidates(drug.name());
            } else {
                candidates = List.of();
            }
            matched.add(new RecognizedDrug(drug.name(), drug.spec(), drug.dosage(), drug.dosageUnit(),
                    drug.timesPerDay(), drug.durationDays(), drug.route(), drug.quantity(), drug.unparsed(),
                    matchedDrugId, exact.size() > 1, candidates));
        }
        return matched;
    }

    /**
     * 模糊候选。关键里的 {@code %} 与 {@code _} 会当通配符用（这个查询本来就是 LIKE）——
     * 「50%葡萄糖注射液」这种真名会让它匹配得比预期宽。在「候选给人看」的场景可以接受，
     * 而它也正是候选**不参与自动对码**的另一条理由。
     */
    private List<DrugCandidate> fuzzyCandidates(String name) {
        return drugRepository.search(name, PageRequest.of(0, CANDIDATE_LIMIT)).stream()
                .map(PrescriptionOcrService::candidate)
                .toList();
    }

    private static DrugCandidate candidate(Drug drug) {
        return new DrugCandidate(drug.getId(), drug.getName(), drug.getGenericName(), drug.getSpec());
    }

    private void requireVisible(PrescriptionOcr row, CurrentUser actor) {
        if (actor == null) {
            throw new BizException(ErrorCode.UNAUTHORIZED);
        }
        boolean visible = switch (actor.role()) {
            case ADMIN, PHARMACIST -> true;
            case PATIENT -> actor.userId().equals(row.getPatientId());
            case DOCTOR -> isOwnConsultation(row, actor);
        };
        // 与 PrescriptionService.requireVisible 一致：看不见就报「不存在」，
        // 报 403 等于确认了「这条记录在，只是不给你看」。
        if (!visible) {
            throw new BizException(ErrorCode.NOT_FOUND, "识别记录不存在");
        }
    }

    /** 没有挂问诊的记录（患者自己上传的）对任何医生都不可见 —— 没有依据说明他该看。 */
    private boolean isOwnConsultation(PrescriptionOcr row, CurrentUser actor) {
        if (row.getConsultationId() == null) {
            return false;
        }
        return consultationRepository.findById(row.getConsultationId())
                .map(Consultation::getDoctorId)
                .filter(actor.userId()::equals)
                .isPresent();
    }

    private static Map<String, Object> rawExtracted(JsonNode node) {
        if (node == null || !node.isObject()) {
            return null;
        }
        // 存的是模型的原样输出（Jackson 往返，键序与嵌套都保留）：读回来时用同一个
        // 解析器解释它，因此不需要第二份「结构 → JSON」的转换代码。
        return MAPPER.convertValue(node, new TypeReference<Map<String, Object>>() {
        });
    }

    private static Integer elapsed(long startedAt) {
        return (int) Math.min(Integer.MAX_VALUE, System.currentTimeMillis() - startedAt);
    }

    private static String textOrNull(JsonNode node) {
        return node != null && node.isTextual() ? node.asText().strip() : null;
    }

    private static String dash(String value) {
        return value == null || value.isBlank() ? "（模型未说明原因）" : value;
    }

    private static String excerpt(JsonNode node) {
        return cap(node == null ? "（空）" : node.toString().replaceAll("\\s+", " "), EXCERPT_MAX);
    }

    private static String cap(String value, int max) {
        if (value == null) {
            return null;
        }
        return value.length() <= max ? value : value.substring(0, max);
    }
}
