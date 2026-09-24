package com.onlinehospital.service.prescription;

import com.onlinehospital.common.BizException;
import com.onlinehospital.common.ErrorCode;
import com.onlinehospital.domain.entity.Consultation;
import com.onlinehospital.domain.entity.Drug;
import com.onlinehospital.domain.entity.Prescription;
import com.onlinehospital.domain.entity.PrescriptionItem;
import com.onlinehospital.domain.enums.ConsultationEventType;
import com.onlinehospital.domain.enums.PrescriptionStatus;
import com.onlinehospital.domain.enums.UserRole;
import com.onlinehospital.messaging.EventPublisher;
import com.onlinehospital.messaging.KafkaTopics;
import com.onlinehospital.messaging.payload.ReviewTask;
import com.onlinehospital.repository.DrugRepository;
import com.onlinehospital.repository.PrescriptionItemRepository;
import com.onlinehospital.repository.PrescriptionRepository;
import com.onlinehospital.security.CurrentUser;
import com.onlinehospital.service.consultation.ConsultationService;
import com.onlinehospital.service.consultation.ConsultationTransitionService;
import com.onlinehospital.service.review.PrescriptionReviewService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 开方与审方的编排。
 *
 * <b>整个开方过程在一个事务里</b>，包括审方那一段（本地维度并行 + 语义维度走模型）。
 * 这样选的代价要对清楚：请求线程会握着一条数据库连接直到审方跑完，
 * 上限是 {@code app.review.parallel-timeout-ms + app.review.semantic-timeout-ms}
 * —— 加上语义维度之后这个上限从 1.5 秒变成了 11.5 秒（默认值），
 * 也就是说**开方接口的并发能力被连接池除以十几秒**（池 20 → 约 1.7 次/秒）。
 * 这不是理论值：模型慢一次，那个请求就真的占着连接等十几秒。
 * 要顶高并发，要么把语义维度挪出事务（它只读处方的快照，不需要跟着回滚），
 * 要么按下面说的把整个编排挪到消费侧异步做。
 * 换来的是没有中间态 —— 一旦任何一步失败，
 * 处方、明细、问诊状态一起回滚，不会留下「处方已 APPROVED 而问诊还停在 PENDING_REVIEW」
 * 那种谁也说不清该信哪边的数据。
 *
 * 真的要顶高并发时，正确的做法不是把这个事务拆开，而是把整个编排挪到 Kafka 消费侧异步做，
 * 接口只负责落一张 DRAFT 处方并返回受理号。那时「中间态」有了明确的名字（待审），
 * 也就不再是问题了。现在没这么做，是因为医生要知道结论才能决定下一步 —— 同步返回结论是这个场景的刚需。
 */
@Service
public class PrescriptionService {

    private static final Logger log = LoggerFactory.getLogger(PrescriptionService.class);
    private static final DateTimeFormatter NO_DATE = DateTimeFormatter.ofPattern("yyyyMMdd");

    /** {@code prescription_no} 列是 VARCHAR(32)：占位号与正式号都必须留在这个宽度内。 */
    static final int PRESCRIPTION_NO_MAX_LENGTH = 32;
    private static final String PENDING_NO_PREFIX = "PENDING-";

    private final PrescriptionRepository prescriptionRepository;
    private final PrescriptionItemRepository itemRepository;
    private final DrugRepository drugRepository;
    private final PrescriptionReviewService reviewService;
    private final ConsultationService consultationService;
    private final ConsultationTransitionService transitionService;
    private final EventPublisher eventPublisher;

    public PrescriptionService(PrescriptionRepository prescriptionRepository,
                               PrescriptionItemRepository itemRepository,
                               DrugRepository drugRepository,
                               PrescriptionReviewService reviewService,
                               ConsultationService consultationService,
                               ConsultationTransitionService transitionService,
                               EventPublisher eventPublisher) {
        this.prescriptionRepository = prescriptionRepository;
        this.itemRepository = itemRepository;
        this.drugRepository = drugRepository;
        this.reviewService = reviewService;
        this.consultationService = consultationService;
        this.transitionService = transitionService;
        this.eventPublisher = eventPublisher;
    }

    /** 开方请求里的一条明细。校验注解留在控制器的请求体上，这里只承载业务字段。 */
    public record ItemCommand(Long drugId,
                              BigDecimal dosage,
                              String dosageUnit,
                              String frequency,
                              Integer timesPerDay,
                              Integer durationDays,
                              String route,
                              Integer quantity) {
    }

    /** 一次开方的结果：处方本身 + 审方结论。 */
    public record IssueResult(Prescription prescription,
                              PrescriptionReviewService.ReviewOutcome review) {
    }

    /**
     * 医生开方：建处方 → 追加 PRESCRIPTION_ISSUED → 审方（本地维度并行，必要时再跑语义维度）→ 追加 REVIEW_DONE。
     */
    @Transactional
    public IssueResult issue(Long consultationId, CurrentUser actor, List<ItemCommand> items) {
        Consultation consultation = consultationService.requireVisible(consultationId, actor);
        requireRole(actor, UserRole.DOCTOR);
        if (!consultation.getDoctorId().equals(actor.userId())) {
            throw new BizException(ErrorCode.FORBIDDEN, "这不是您的问诊");
        }
        if (items == null || items.isEmpty()) {
            // 空处方在审方那一步会被拒（ReviewService 有判），但那时处方行已经插进去了。
            // 在这里拦一道，错误信息也更有指向性。
            throw new BizException(ErrorCode.BAD_REQUEST, "处方至少要有一条明细");
        }

        Map<Long, Drug> drugs = loadDrugs(items);

        Prescription prescription = new Prescription();
        prescription.setConsultationId(consultationId);
        prescription.setDoctorId(actor.userId());
        prescription.setPatientId(consultation.getPatientId());
        prescription.setStatus(PrescriptionStatus.PENDING_REVIEW);
        // 处方编号要含主键，而主键只有插进去才知道。先放一个唯一占位 ——
        // 不能放空串或固定值：uk_prescription_no 是唯一索引，两条并发的占位会互相撞。
        //
        // 长度必须 <= prescription_no 的 VARCHAR(32)。这里曾经是
        // `"PENDING-" + UUID.randomUUID()` = 44 字符，于是**每一条开方都在这次
        // saveAndFlush 上撞 Data too long for column 'prescription_no'**（500）——
        // 开方这个功能从来没有成功过一次，而它零测试覆盖，所以一直没人发现。
        // 2026-09-24 起真服务、走 HTTP 跑完整闭环时才暴露。
        prescription.setPrescriptionNo(pendingNo());

        Prescription saved = prescriptionRepository.saveAndFlush(prescription);
        saved.setPrescriptionNo(formatNo(saved.getId()));
        saved = prescriptionRepository.saveAndFlush(saved);

        itemRepository.saveAll(toItems(saved.getId(), items, drugs));
        itemRepository.flush();

        // 状态机在这里判「现在能不能开方」：只有 IN_PROGRESS 能迁移到 PENDING_REVIEW，
        // 而在 PENDING_REVIEW 上再开一张会被自迁移禁令挡住（自迁移是禁止的）。
        transitionService.apply(consultationId, ConsultationEventType.PRESCRIPTION_ISSUED,
                Map.of("prescriptionId", saved.getId(),
                        "itemCount", items.size(),
                        "prescriptionNo", saved.getPrescriptionNo()),
                actor);

        PrescriptionReviewService.ReviewOutcome outcome = reviewService.review(saved.getId());
        advanceConsultation(consultationId, outcome);
        if (outcome.status() == PrescriptionStatus.PENDING_REVIEW) {
            // 投递重审任务的**唯一**一处。放在 issue() 而不是 advanceConsultation()，
            // 是为了让它只挂在「医生开方」这个动作上 —— 见 publishReReviewTask 的注释。
            publishReReviewTask(consultationId, saved.getId(), outcome);
        }

        log.info("开方完成 consultationId={} prescriptionId={} 结论={} 风险={}",
                consultationId, saved.getId(), outcome.status(), outcome.riskLevel());
        return new IssueResult(findById(saved.getId()), outcome);
    }

    /**
     * 药师发起（或重跑）审方。
     *
     * 与开方走同一条 {@code advanceConsultation} —— 结论如何影响问诊状态只有一处实现。
     * 重跑的正当场景只有一个：处方被拒后医生改了方（那是一张新处方），
     * 或上一次审方因维度跑挂而留在 PENDING_REVIEW。
     */
    @Transactional
    public PrescriptionReviewService.ReviewOutcome review(Long prescriptionId, CurrentUser actor) {
        requireRole(actor, UserRole.PHARMACIST);

        Prescription prescription = prescriptionRepository.findById(prescriptionId)
                .orElseThrow(() -> new BizException(ErrorCode.NOT_FOUND, "处方不存在"));
        // 提前拦一道只为把错误说清楚；真拦住的是 ReviewService 自己的早停与落库时的 CAS。
        if (prescription.getStatus() != PrescriptionStatus.PENDING_REVIEW) {
            throw new BizException(ErrorCode.ILLEGAL_STATE_TRANSITION,
                    String.format("处方当前为 %s，只有待审处方可以审方", prescription.getStatus()));
        }

        PrescriptionReviewService.ReviewOutcome outcome = reviewService.review(prescriptionId);
        advanceConsultation(prescription.getConsultationId(), outcome);
        return outcome;
    }

    /**
     * 系统触发的重审：没有操作人。给 {@code PrescriptionReviewConsumer} 用。
     *
     * 与 {@link #review} 的区别只有两点：不校验角色（消息没有操作人，不是「某个人」发起的），
     * 以及**不会再投一次重审任务**（{@link #advanceConsultation} 本身不投，
     * 投递只在 {@link #issue} 里）。第二点是硬的：重审之后再投一条，就是消息风暴。
     *
     * 状态已不是待审时抛 {@code ILLEGAL_STATE_TRANSITION}，而不是静默返回 ——
     * 由消费侧决定把它当成功还是失败（它当成功，理由见消费者那边的注释）。
     * 在这里吞掉的话，「这条任务到底做没做事」就没有人分得清了。
     */
    @Transactional
    public PrescriptionReviewService.ReviewOutcome reReview(Long prescriptionId) {
        Prescription prescription = prescriptionRepository.findById(prescriptionId)
                .orElseThrow(() -> new BizException(ErrorCode.NOT_FOUND, "处方不存在"));

        if (prescription.getStatus() != PrescriptionStatus.PENDING_REVIEW) {
            throw new BizException(ErrorCode.ILLEGAL_STATE_TRANSITION,
                    String.format("处方当前为 %s，只有待审处方可以审方", prescription.getStatus()));
        }

        PrescriptionReviewService.ReviewOutcome outcome = reviewService.review(prescriptionId);
        advanceConsultation(prescription.getConsultationId(), outcome);
        log.info("系统重审完成 prescriptionId={} 结论={} 风险={}",
                prescriptionId, outcome.status(), outcome.riskLevel());
        return outcome;
    }

    /**
     * 发药：APPROVED → DISPENSED。
     *
     * 这是药师这一侧真正的终态动作 —— 审方是机器跑的，发药必须有人签字。
     * 没有它的话，药师角色在整个闭环里只剩「点一下让机器重跑」，那不是一个角色。
     */
    @Transactional
    public Prescription dispense(Long prescriptionId, CurrentUser actor) {
        requireRole(actor, UserRole.PHARMACIST);

        Prescription prescription = prescriptionRepository.findById(prescriptionId)
                .orElseThrow(() -> new BizException(ErrorCode.NOT_FOUND, "处方不存在"));

        int affected = prescriptionRepository.compareAndSetStatus(
                prescriptionId, PrescriptionStatus.APPROVED, PrescriptionStatus.DISPENSED);
        if (affected == 0) {
            // 未通过的处方绝不能发药 —— 这正是 PRESCRIPTION_NOT_REVIEWED 这个错误码存在的理由
            throw new BizException(ErrorCode.PRESCRIPTION_NOT_REVIEWED,
                    String.format("处方当前为 %s，未通过审核的处方不能发药", prescription.getStatus()));
        }

        log.info("处方已发药 prescriptionId={} by={}", prescriptionId, actor.userId());
        return findById(prescriptionId);
    }

    public List<Prescription> byConsultation(Long consultationId, CurrentUser actor) {
        consultationService.requireVisible(consultationId, actor);
        return prescriptionRepository.findByConsultationIdOrderByIdAsc(consultationId);
    }

    /** 药师的待审队列。 */
    public List<Prescription> pendingForReview() {
        return prescriptionRepository.findByStatusOrderByCreatedAtAsc(PrescriptionStatus.PENDING_REVIEW);
    }

    public Prescription findById(Long prescriptionId) {
        return prescriptionRepository.findById(prescriptionId)
                .orElseThrow(() -> new BizException(ErrorCode.NOT_FOUND, "处方不存在"));
    }

    /** 处方可见性：患者本人、开方医生、药师、管理员。 */
    public Prescription requireVisible(Long prescriptionId, CurrentUser actor) {
        Prescription prescription = findById(prescriptionId);
        if (actor == null) {
            throw new BizException(ErrorCode.UNAUTHORIZED);
        }
        boolean visible = switch (actor.role()) {
            case ADMIN, PHARMACIST -> true;
            case DOCTOR -> prescription.getDoctorId().equals(actor.userId());
            case PATIENT -> prescription.getPatientId().equals(actor.userId());
        };
        if (!visible) {
            throw new BizException(ErrorCode.NOT_FOUND, "处方不存在");
        }
        return prescription;
    }

    public List<PrescriptionItem> itemsOf(Long prescriptionId) {
        return itemRepository.findByPrescriptionIdOrderByIdAsc(prescriptionId);
    }

    /**
     * 审方结论 → 问诊状态。
     *
     * <b>只有处方真的离开了 PENDING_REVIEW 才追加事件。</b>
     * 有任何一维 ERROR 时结论是「留在待审」（见 {@link com.onlinehospital.service.review.ReviewAggregator}），
     * 此时若照发一条 REVIEW_DONE，而 payload 里写不出 approved=true，
     * 重算会把问诊推回 IN_PROGRESS —— 等于「机器没审出来」被记成了「医生被打了回票」。
     */
    private void advanceConsultation(Long consultationId, PrescriptionReviewService.ReviewOutcome outcome) {
        if (outcome.status() == PrescriptionStatus.PENDING_REVIEW) {
            log.warn("审方未得出结论，问诊留在 PENDING_REVIEW consultationId={} 处方={}",
                    consultationId, outcome.prescriptionId());
            return;
        }

        boolean approved = outcome.status() == PrescriptionStatus.APPROVED;
        // 系统事件（不是某个人点的），actor 落 NULL
        transitionService.apply(consultationId, ConsultationEventType.REVIEW_DONE,
                Map.of("prescriptionId", outcome.prescriptionId(),
                        "approved", approved,
                        "riskLevel", outcome.riskLevel().name()),
                null);
    }

    /**
     * 投一条「这张处方需要再审一次」的任务。
     *
     * <b>只有 {@link #issue} 会调它，消费侧绝不回头再投一条。</b>
     * 这是整条异步链里最容易写成消息风暴的地方：消费者重跑审方 → 结论仍是
     * 「未得出结论」→ 若它也投一条任务，就会消费 → 投递 → 消费地转下去，
     * 一个永远审不出结论的处方能把整个 topic 的消费能力吃干。
     * 所以停下来的地方明确规定在**医生那一次开方动作**上：
     * 一条任务、消费侧自带 4 次退避重试、还不行就进死信等人工 —— 到此为止。
     *
     * 投递用 afterCommit：与问诊通知同一个理由（见 {@code EventPublisher.publishAfterCommit}），
     * 而且这里更硬 —— 事务回滚后消费侧查不到这张处方，异常是确定性的，
     * 会直接被划进「不重试」而原样进死信，一条注定失败的消息还得先等人来清。
     */
    private void publishReReviewTask(Long consultationId,
                                     Long prescriptionId,
                                     PrescriptionReviewService.ReviewOutcome outcome) {
        eventPublisher.publishAfterCommit(
                KafkaTopics.PRESCRIPTION_REVIEW,
                String.valueOf(prescriptionId),
                new ReviewTask(prescriptionId, consultationId, outcome.summary()));
    }

    /**
     * 一次把所有引用到的药品查出来，缺一个就整张拒绝。
     *
     * 不「跳过不认识的药品」：那样医生会拿到一张少了一味药的处方，
     * 而审方是对着**剩下的**药跑的，结论看起来完全正常。这是审方系统里最危险的一类静默降级。
     */
    private Map<Long, Drug> loadDrugs(List<ItemCommand> items) {
        Set<Long> ids = new HashSet<>();
        for (ItemCommand item : items) {
            if (item.drugId() == null) {
                throw new BizException(ErrorCode.BAD_REQUEST, "处方明细缺少药品 id");
            }
            ids.add(item.drugId());
        }

        Map<Long, Drug> drugs = drugRepository.findByIdIn(ids).stream()
                .collect(Collectors.toMap(Drug::getId, Function.identity(), (a, b) -> a));

        if (drugs.size() != ids.size()) {
            Set<Long> missing = new HashSet<>(ids);
            missing.removeAll(drugs.keySet());
            throw new BizException(ErrorCode.BAD_REQUEST, "药品不存在: " + missing);
        }
        return drugs;
    }

    private List<PrescriptionItem> toItems(Long prescriptionId,
                                           List<ItemCommand> commands,
                                           Map<Long, Drug> drugs) {
        return commands.stream().map(command -> {
            PrescriptionItem item = new PrescriptionItem();
            item.setPrescriptionId(prescriptionId);
            item.setDrugId(command.drugId());
            item.setDosage(requirePositive(command.dosage(), "单次剂量"));
            // 单位缺省时用药品自带的；再缺就报错 —— 剂量没有单位等于没有剂量
            String unit = firstNonBlank(command.dosageUnit(), drugs.get(command.drugId()).getDoseUnit());
            if (unit == null) {
                throw new BizException(ErrorCode.BAD_REQUEST, "缺少剂量单位: " + command.drugId());
            }
            item.setDosageUnit(unit);
            item.setFrequency(requireText(command.frequency(), "频次"));
            item.setTimesPerDay(requirePositive(command.timesPerDay(), "每日次数"));
            item.setDurationDays(requirePositive(command.durationDays(), "用药天数"));
            item.setRoute(requireText(command.route(), "给药途径"));
            item.setQuantity(requirePositive(command.quantity(), "数量"));
            return item;
        }).toList();
    }

    /** 正式处方号：16 字符（RX + 8 位日期 + 6 位序号），远在 32 以内。 */
    private static String formatNo(Long prescriptionId) {
        return "RX" + LocalDate.now().format(NO_DATE) + String.format("%06d", prescriptionId);
    }

    /**
     * 插入主键之前占坑用的处方号。
     *
     * 截断到列宽之内：{@code PENDING-}(8) + 16 个十六进制位 = 24 字符。
     * 64 bit 的随机量对「同一瞬间并发插入的几张处方」足够唯一 ——
     * 这个值只活到主键回来为止，随即被 {@link #formatNo} 覆盖。
     */
    static String pendingNo() {
        int randomChars = PRESCRIPTION_NO_MAX_LENGTH - PENDING_NO_PREFIX.length();
        return PENDING_NO_PREFIX + UUID.randomUUID().toString().replace("-", "")
                .substring(0, randomChars);
    }

    private static String firstNonBlank(String a, String b) {
        if (a != null && !a.isBlank()) {
            return a;
        }
        return b == null || b.isBlank() ? null : b;
    }

    private static String requireText(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new BizException(ErrorCode.BAD_REQUEST, field + "不能为空");
        }
        return value;
    }

    private static <T extends Number> T requirePositive(T value, String field) {
        if (value == null || value.doubleValue() <= 0) {
            throw new BizException(ErrorCode.BAD_REQUEST, field + "必须为正数");
        }
        return value;
    }

    private void requireRole(CurrentUser actor, UserRole expected) {
        if (actor == null || actor.role() != expected) {
            throw new BizException(ErrorCode.FORBIDDEN, "需要 " + expected + " 角色");
        }
    }
}
