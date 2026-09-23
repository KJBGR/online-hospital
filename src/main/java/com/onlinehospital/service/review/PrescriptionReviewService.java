package com.onlinehospital.service.review;

import com.onlinehospital.common.BizException;
import com.onlinehospital.common.ErrorCode;
import com.onlinehospital.domain.entity.Consultation;
import com.onlinehospital.domain.entity.Drug;
import com.onlinehospital.domain.entity.Prescription;
import com.onlinehospital.domain.entity.PrescriptionItem;
import com.onlinehospital.domain.enums.PrescriptionStatus;
import com.onlinehospital.domain.enums.ReviewDimension;
import com.onlinehospital.domain.enums.RiskLevel;
import com.onlinehospital.repository.ConsultationRepository;
import com.onlinehospital.repository.DrugRepository;
import com.onlinehospital.repository.PrescriptionItemRepository;
import com.onlinehospital.repository.PrescriptionRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 一次审方的用例入口：载入上下文 → 交给 {@link ReviewSupervisor} 驱动各维度 agent
 * → 汇总 → 一个事务落库。
 *
 * <b>调度策略不在这里。</b>「谁跑、跑多久、什么条件下跑」是 {@link ReviewPhase} 的声明，
 * 由 {@link ReviewSupervisor} 执行；本类只负责把阶段计划拼出来（见 {@link #planPhases}）、
 * 把数据库里的上下文备齐、以及把结果落库。分开的理由是可测性：
 * 调度策略原先埋在这个类里，要测「语义段有自己的预算」得先 mock 掉六个仓储，
 * 于是那些测试写的其实不是调度。
 *
 * <b>并行只覆盖维度那一层。</b>载入和落库都是单线程的，因为它们各自只有一个数据库往返，
 * 并行化只会把连接池打散（本项目连接池 20，每个维度各占一条是最坏用法）。
 *
 * <b>阶段划分与闸门。</b>本地维度（毫秒级的规则与图查询）并作一批，共用
 * {@code parallel-timeout-ms}；语义维度走模型、秒级，单独一批、单独预算
 * {@code app.review.semantic-timeout-ms}，且只在本地段没给出决定性结论时才跑。
 * 为什么必须分两批：同一个 1500ms 预算管着两者的话，语义维度**每一次都会超时**，
 * 于是它恒定 ERROR —— 一个永远不生效却看起来「已接入」的维度。
 * 为什么可以跳过第二批：见 {@link ReviewPhase.PhaseGate#UNLESS_ALREADY_DECIDED}，
 * 那里的措辞是精确的（跳过只会让结论更果断，不会让它更宽松），别在这里另写一版。
 *
 * <b>失败路径是这套东西的主要设计内容</b>，写在 {@link ReviewSupervisor} 的类注释里 ——
 * 「某个维度跑挂了，处方以全维度通过的姿态放行」是审方系统最不能出的一类错，
 * 而所有把失败变成结果的判断都在那一层。
 */
@Service
public class PrescriptionReviewService {

    private static final Logger log = LoggerFactory.getLogger(PrescriptionReviewService.class);

    /** 调度策略。阶段计划在构造期定好，见 {@link #planPhases}。 */
    private final ReviewSupervisor supervisor;

    private final PrescriptionRepository prescriptionRepository;
    private final PrescriptionItemRepository itemRepository;
    private final DrugRepository drugRepository;
    private final ConsultationRepository consultationRepository;
    private final PrescriptionReviewPersister persister;

    public PrescriptionReviewService(List<DimensionReviewer> reviewers,
                                     @Qualifier("reviewExecutor") ExecutorService reviewExecutor,
                                     PrescriptionRepository prescriptionRepository,
                                     PrescriptionItemRepository itemRepository,
                                     DrugRepository drugRepository,
                                     ConsultationRepository consultationRepository,
                                     PrescriptionReviewPersister persister,
                                     @Value("${app.review.parallel-timeout-ms:1500}") long parallelTimeoutMs,
                                     @Value("${app.review.semantic-timeout-ms:10000}") long semanticTimeoutMs,
                                     @Value("${app.llm.timeout-ms:8000}") long llmTimeoutMs) {
        this.prescriptionRepository = prescriptionRepository;
        this.itemRepository = itemRepository;
        this.drugRepository = drugRepository;
        this.consultationRepository = consultationRepository;
        this.persister = persister;
        this.supervisor = new ReviewSupervisor(
                planPhases(reviewers, parallelTimeoutMs, semanticTimeoutMs, llmTimeoutMs), reviewExecutor);
    }

    /**
     * 把注册进来的 agent 排成阶段计划，并在启动期校验这份计划自洽。
     *
     * 阶段划分按 {@link ReviewDimension#required()}：必需维度是毫秒级的规则与图查询，
     * 可并作一批；可选维度走模型，秒级，单独一批、单独预算。
     */
    private static List<ReviewPhase> planPhases(List<DimensionReviewer> reviewers,
                                                long parallelTimeoutMs,
                                                long semanticTimeoutMs,
                                                long llmTimeoutMs) {
        // 启动即校验所有维度都已注册。少一个的话，那一批会静默退化成少跑一维，
        // 而汇总那层补出来的 ERROR 只会在运行时才看得见 —— 那太晚了。
        Set<ReviewDimension> registered = reviewers.stream()
                .map(DimensionReviewer::dimension)
                .collect(Collectors.toCollection(() -> EnumSet.noneOf(ReviewDimension.class)));
        if (registered.size() != ReviewDimension.values().length) {
            Set<ReviewDimension> missing = new HashSet<>(Set.of(ReviewDimension.values()));
            missing.removeAll(registered);
            throw new IllegalStateException("审方维度注册不全，缺少: " + missing + "，已注册: " + registered);
        }

        List<DimensionReviewer> local = reviewers.stream().filter(r -> r.dimension().required()).toList();
        List<DimensionReviewer> semantic = reviewers.stream().filter(r -> !r.dimension().required()).toList();

        // 语义预算必须容得下至少一次完整的模型调用。
        // 配小了的话外层预算会在第一次调用进行到一半时把它掐掉，语义维度**恒定超时**，
        // 而它看起来像「模型太慢」—— 排查方向会完全跑偏。这种成对配置必须在启动时就校验。
        if (!semantic.isEmpty() && semanticTimeoutMs < llmTimeoutMs) {
            throw new IllegalStateException(String.format(
                    "app.review.semantic-timeout-ms(%d) 小于 app.llm.timeout-ms(%d)："
                            + "外层预算会在第一次模型调用完成之前就取消它，语义审方将恒定超时。"
                            + "把语义预算提到至少 %d", semanticTimeoutMs, llmTimeoutMs, llmTimeoutMs));
        }

        return List.of(
                new ReviewPhase("本地维度", local, parallelTimeoutMs, ReviewPhase.PhaseGate.ALWAYS),
                new ReviewPhase("语义审方", semantic, semanticTimeoutMs,
                        ReviewPhase.PhaseGate.UNLESS_ALREADY_DECIDED, "不再消耗一次模型调用"));
    }

    public record ReviewOutcome(Long prescriptionId,
                                PrescriptionStatus status,
                                RiskLevel riskLevel,
                                String summary,
                                List<ReviewDimensionResult> dimensions,
                                long totalLatencyMs,
                                boolean statusChanged) {
    }

    public ReviewOutcome review(Long prescriptionId) {
        long startedAt = System.currentTimeMillis();

        Prescription prescription = prescriptionRepository.findById(prescriptionId)
                .orElseThrow(() -> new BizException(ErrorCode.NOT_FOUND, "处方不存在: " + prescriptionId));

        // 早停：只有待审处方能审。落库那边还有一次 CAS 兜底，这里拦一道是为了
        // 不白白跑各维度（它们要查图、要读多条药品、可能还要调一次模型），
        // 也为了让错误信息说人话。
        if (prescription.getStatus() != PrescriptionStatus.PENDING_REVIEW) {
            throw new BizException(ErrorCode.ILLEGAL_STATE_TRANSITION,
                    String.format("处方 %d 当前为 %s，只有 %s 的处方可以审方",
                            prescriptionId, prescription.getStatus(), PrescriptionStatus.PENDING_REVIEW));
        }

        List<PrescriptionItem> items = itemRepository.findByPrescriptionIdOrderByIdAsc(prescriptionId);
        if (items.isEmpty()) {
            // 空处方不是「没查出风险」，是根本无从审起。返回各维度全 PASS 是最坏的做法。
            throw new BizException(ErrorCode.BAD_REQUEST, "处方没有明细，无法审核: " + prescriptionId);
        }

        Map<Long, Drug> drugs = drugRepository.findByIdIn(items.stream().map(PrescriptionItem::getDrugId).toList())
                .stream()
                .collect(Collectors.toMap(Drug::getId, Function.identity(), (a, b) -> a));

        ReviewContext context = new ReviewContext(prescription, items, drugs, chiefComplaintOf(prescription));

        List<ReviewDimensionResult> results = supervisor.run(context);
        ReviewAggregator.Outcome outcome = ReviewAggregator.aggregate(results);

        PrescriptionReviewPersister.PersistResult persisted = persister.persist(prescriptionId, results, outcome);

        long totalLatencyMs = System.currentTimeMillis() - startedAt;
        log.info("审方完成 prescriptionId={} 结论={} 状态={} 总耗时={}ms 各维度={}",
                prescriptionId, outcome.riskLevel(), outcome.targetStatus(), totalLatencyMs,
                results.stream().map(r -> r.dimension() + ":" + r.verdict() + "/" + r.latencyMs() + "ms").toList());

        return new ReviewOutcome(prescriptionId, outcome.targetStatus(), outcome.riskLevel(),
                outcome.summary(), results, totalLatencyMs, persisted.statusChanged());
    }

    private String chiefComplaintOf(Prescription prescription) {
        return consultationRepository.findById(prescription.getConsultationId())
                .map(Consultation::getChiefComplaint)
                .orElse(null);
    }
}
