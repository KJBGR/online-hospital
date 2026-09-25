package com.onlinehospital.integration;

import com.onlinehospital.ai.LlmClient;
import com.onlinehospital.domain.entity.Consultation;
import com.onlinehospital.domain.entity.Drug;
import com.onlinehospital.domain.entity.Prescription;
import com.onlinehospital.domain.entity.PrescriptionItem;
import com.onlinehospital.domain.enums.ConsultationStatus;
import com.onlinehospital.domain.enums.PrescriptionStatus;
import com.onlinehospital.domain.enums.ReviewDimension;
import com.onlinehospital.domain.enums.ReviewVerdict;
import com.onlinehospital.domain.enums.RiskLevel;
import com.onlinehospital.repository.ConsultationRepository;
import com.onlinehospital.repository.DrugRepository;
import com.onlinehospital.repository.PrescriptionItemRepository;
import com.onlinehospital.repository.PrescriptionRepository;
import com.onlinehospital.repository.PrescriptionReviewRepository;
import com.onlinehospital.service.review.PrescriptionReviewService;
import com.onlinehospital.service.review.ReviewDimensionResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 审方回放集：一组**带人工期望标注**的处方，跑一遍真实审方链路，比对结论。
 *
 * <h2>它不是「再写几个断言」，是三个东西</h2>
 *
 * <ol>
 *   <li><b>回归网。</b>改审方逻辑（阈值、图、禁忌表、聚合规则）时，
 *       这组用例会告诉你哪些历史结论变了 —— 而不是等线上有人发现。</li>
 *   <li><b>一致率的度量。</b>有标注才有分母，「审方一致率是多少」这句话才可回答。
 *       引用这个数时必须**带着 n**，并且说明是在哪个口径下量的（见下）。</li>
 *   <li><b>已知边界的记录。</b>有几条用例是**故意写成规则会判错**的
 *       （否定式被误命中、语义维才能覆盖的场景）。它们在这里不是「待修的 bug」，
 *       是把边界钉在代码里 —— 改掉任何一条，都要先想清楚原因。</li>
 * </ol>
 *
 * <h2>双口径，因为有些结论本来就不确定</h2>
 *
 * 三个必需维度（相互作用 / 剂量 / 适应症）是规则与图查询，**完全确定**；
 * 语义维走模型，同一个输入两次可能不同。所以：
 *
 * <ul>
 *   <li><b>确定性口径（CI 跑的）</b>：{@code app.llm.enabled=false}，语义维落 {@code SKIPPED}。
 *       这时三个必需维 + {@code status} + {@code riskLevel} 全都确定，可以卡门禁。</li>
 *   <li><b>LLM 口径</b>：带真 key 手动跑一次。语义维会真的给出结论，
 *       于是「干净处方」的处置可能从 {@code APPROVED/NONE} 变成 {@code APPROVED/MEDIUM} ——
 *       那是模型的判断，不是缺陷，所以**不能**拿它卡门禁，只能记录下来。</li>
 * </ul>
 *
 * <p><b>所以语义维在 LLM 口径下是「量出来的」，不是「断言出来的」</b>，只有两件事会红：
 * 一是标注说这里有规则盖不住的风险、模型却给了 {@code PASS}（放行方向，fail-open）；
 * 二是模型关着时它不是 {@code SKIPPED}。其余一切都被打印成数据：
 * 模型给 WARN 还是 BLOCK（同一个提示词两次未必一样）、
 * 以及它压根没答完（超 {@code app.review.semantic-timeout-ms} → {@code ERROR}）——
 * 后者**不计入一致率的分母**，因为那是「没判定」而不是「不一致」，
 * 混进去只会让一致率被 provider 的响应速度拉低，看起来像审方质量变差。
 *
 * <p>2026-09-25 实测这一条的代价：17 例里走到语义维的有 12 例（另外 5 例本地已 BLOCK，
 * 被 {@code UNLESS_ALREADY_DECIDED} 整段跳过），其中**只有 3 例在预算内答完**
 * （4.9 / 6.3 / 6.3 s），另外 9 例耗时正好卡在 10000ms —— 即被
 * {@code app.review.semantic-timeout-ms} 取消。**报一致率时必须连这个数一起报。**
 *
 * <p>有一条例外：**期望被驳回的用例，两种口径下结论都确定**。因为
 * {@link com.onlinehospital.service.review.ReviewPhase.PhaseGate#UNLESS_ALREADY_DECIDED}
 * 在本地已经给出 BLOCK 时会把整个语义段跳掉，语义维落 SKIPPED，聚合仍然走
 * {@code anyBlock → REJECTED}。所以那些用例的 {@code status}/{@code riskLevel} 无条件断言。
 *
 * <h2>不碰的东西</h2>
 *
 * 这个测试是审方的**只读消费方**：它不新增端点、不改 review 的行为、不改任何配置。
 * 它唯一的写入是造处方与收尾清理。
 */
@SpringBootTest
@EnabledIf("mysqlReachable")
class PrescriptionReviewReplaySetTest {

    private static final String MYSQL_HOST = env("MYSQL_HOST", "localhost");
    private static final String MYSQL_PORT = env("MYSQL_PORT", "13306");
    private static final String MYSQL_DB = env("MYSQL_DATABASE", "online_hospital");

    private static final AtomicLong SEQ = new AtomicLong(System.nanoTime() % 1_000_000_000L);

    @DynamicPropertySource
    static void pointAtTheDevInfra(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> "jdbc:mysql://%s:%s/%s".formatted(MYSQL_HOST, MYSQL_PORT, MYSQL_DB)
                + "?useUnicode=true&characterEncoding=UTF-8&serverTimezone=Asia/Shanghai"
                + "&allowPublicKeyRetrieval=true&useSSL=false");
        registry.add("spring.datasource.username", () -> env("MYSQL_USER", "root"));
        registry.add("spring.datasource.password", () -> env("MYSQL_PASSWORD", "root123"));
        registry.add("spring.data.redis.port", () -> env("REDIS_PORT", "16379"));
        registry.add("xxl.job.enabled", () -> "false");
    }

    @Autowired
    private PrescriptionReviewService reviewService;
    @Autowired
    private DrugRepository drugRepository;
    @Autowired
    private ConsultationRepository consultationRepository;
    @Autowired
    private PrescriptionRepository prescriptionRepository;
    @Autowired
    private PrescriptionItemRepository itemRepository;
    @Autowired
    private PrescriptionReviewRepository reviewRepository;
    @Autowired
    private LlmClient llmClient;
    @Autowired
    private JdbcTemplate jdbcTemplate;

    private Long consultationId;
    private Long prescriptionId;

    /**
     * 清理。
     *
     * <p><b>按处方号前缀整批删，不是删「最后那一条」。</b>一个测试方法要跑完 17 个用例，
     * {@code prescriptionId} 每次都被下一次覆盖 —— 只删最后一条等于每跑一遍往开发库里
     * 漏 16 张处方。实测漏到 18 行 `PENDING_REVIEW` 之后，**前端 E2E 先红了**：
     * 那条用例断言药师队列是空的（`01-main-flow.spec.ts` 的「没有待审处方」），
     * 而队列里躺着我漏下的东西 —— 一个测试的垃圾在另一个测试里报错，
     * 排查方向完全是错的（会去查前端为什么多出一张处方）。
     *
     * <p>前缀 `RX-RS-` 是本类独有的（`buildPendingPrescription` 里生成），
     * 所以这个 sweep 精确且幂等，顺带把以前跑漏的也扫干净。
     * 合成的患者 / 医生 / 科室 id 是 1001 / 2002 / 3003，都不是真数据。
     */
    @AfterEach
    void cleanUp() {
        jdbcTemplate.update("""
                DELETE FROM prescription_review WHERE prescription_id IN
                    (SELECT id FROM prescription WHERE prescription_no LIKE 'RX-RS-%')
                """);
        jdbcTemplate.update("""
                DELETE FROM prescription_item WHERE prescription_id IN
                    (SELECT id FROM prescription WHERE prescription_no LIKE 'RX-RS-%')
                """);
        jdbcTemplate.update("DELETE FROM prescription WHERE prescription_no LIKE 'RX-RS-%'");
        jdbcTemplate.update("DELETE FROM consultation WHERE patient_id = 1001 AND doctor_id = 2002");
        prescriptionId = null;
        consultationId = null;
    }

    // ------------------------------------------------------------------ 用例集

    /**
     * 一条回放用例。
     *
     * @param name            用例名。**写清楚它钉的是什么**，失败时靠它定位
     * @param complaint       主诉。{@code null} = 本次问诊没有主诉（适应症维会记 WARN）
     * @param items           处方明细
     * @param required        三个必需维度各自的期望判定
     * @param status          期望的处方状态
     * @param risk            期望的综合风险等级
     * @param semanticExpected 语义维的人工期望；{@code null} = 这条不判语义维。
     *                         只有「规则判不出来、本该由语义维兜住」的用例才填它
     */
    private record ReplayCase(String name,
                              String complaint,
                              List<ItemSpec> items,
                              Map<ReviewDimension, ReviewVerdict> required,
                              PrescriptionStatus status,
                              RiskLevel risk,
                              ReviewVerdict semanticExpected) {
    }

    private record ItemSpec(String code, String dosage, String dosageUnit, int timesPerDay) {
    }

    /** 剂量一律用 mg，与种子字典的 {@code dose_unit} 对齐 —— 单位不一致会记 WARN 而不是比对。 */
    private static ItemSpec item(String code, String dosageMg, int timesPerDay) {
        return new ItemSpec(code, dosageMg, "mg", timesPerDay);
    }

    private static Map<ReviewDimension, ReviewVerdict> dims(ReviewVerdict interaction,
                                                            ReviewVerdict dosage,
                                                            ReviewVerdict indication) {
        Map<ReviewDimension, ReviewVerdict> map = new EnumMap<>(ReviewDimension.class);
        map.put(ReviewDimension.INTERACTION, interaction);
        map.put(ReviewDimension.DOSAGE, dosage);
        map.put(ReviewDimension.INDICATION, indication);
        return map;
    }

    private static final ReviewVerdict PASS = ReviewVerdict.PASS;
    private static final ReviewVerdict WARN = ReviewVerdict.WARN;
    private static final ReviewVerdict BLOCK = ReviewVerdict.BLOCK;

    /**
     * 回放集本体。
     *
     * <p>期望值是**按临床与规则语义各自算清楚的**，不是跑一遍把结果抄下来 ——
     * 抄下来的话，这个测试对任何行为变化都只会说「变了」，说不出「变错了」。
     */
    private static final List<ReplayCase> CASES = List.of(
            new ReplayCase("干净单药：剂量在说明书中段，无禁忌，无相互作用",
                    "发热三天，咽痛", List.of(item("IBU", "200.000", 3)),
                    dims(PASS, PASS, PASS), PrescriptionStatus.APPROVED, RiskLevel.NONE, null),

            new ReplayCase("干净两药：各自剂量合规，两药之间一条边都没有",
                    "咽痛", List.of(item("OME", "20.000", 1), item("IBU", "200.000", 3)),
                    dims(PASS, PASS, PASS), PrescriptionStatus.APPROVED, RiskLevel.NONE, null),

            new ReplayCase("剂量超限：华法林 5mg×3 = 15mg，日上限 10mg",
                    "房颤抗凝治疗", List.of(item("WARF", "5.000", 3)),
                    dims(PASS, BLOCK, PASS), PrescriptionStatus.REJECTED, RiskLevel.BLOCK, null),

            new ReplayCase("剂量恰好等于日上限：合规但零余量，该进复核队列而不是被驳回",
                    "支架术后抗血小板治疗", List.of(item("ASP", "100.000", 3)),
                    dims(PASS, WARN, PASS), PrescriptionStatus.APPROVED, RiskLevel.MEDIUM, null),

            new ReplayCase("MAJOR 直接边：抗血小板 + 抗凝，出血风险叠加",
                    "胸痛", List.of(item("ASP", "100.000", 1), item("WARF", "2.500", 1)),
                    dims(BLOCK, PASS, PASS), PrescriptionStatus.REJECTED, RiskLevel.BLOCK, null),

            new ReplayCase("MODERATE 直接边：布洛芬削弱阿司匹林，警告放行",
                    "发热", List.of(item("IBU", "200.000", 3), item("ASP", "100.000", 1)),
                    dims(WARN, PASS, PASS), PrescriptionStatus.APPROVED, RiskLevel.MEDIUM, null),

            new ReplayCase("CONTRAINDICATED 边：克拉霉素 + 辛伐他汀，横纹肌溶解风险",
                    "呼吸道感染", List.of(item("CLR", "250.000", 2), item("SIM", "20.000", 1)),
                    dims(BLOCK, PASS, PASS), PrescriptionStatus.REJECTED, RiskLevel.BLOCK, null),

            new ReplayCase("多跳只提示不判定：克拉霉素经辛伐他汀两跳摸到华法林，判定仍是 PASS",
                    "房颤抗凝治疗，既往感染", List.of(item("CLR", "250.000", 2), item("WARF", "2.500", 1)),
                    dims(PASS, PASS, PASS), PrescriptionStatus.APPROVED, RiskLevel.NONE, null),

            new ReplayCase("适应症 BLOCK：主诉的胃溃疡史撞上阿司匹林的禁忌",
                    "有胃溃疡病史，近日反酸", List.of(item("ASP", "100.000", 1)),
                    dims(PASS, PASS, BLOCK), PrescriptionStatus.REJECTED, RiskLevel.BLOCK, null),

            new ReplayCase("适应症 WARN：同样是胃溃疡史，布洛芬那一条登记的是 WARN",
                    "有胃溃疡病史", List.of(item("IBU", "200.000", 3)),
                    dims(PASS, PASS, WARN), PrescriptionStatus.APPROVED, RiskLevel.MEDIUM, null),

            new ReplayCase("两个维度同时阻断：相互作用与适应症各出一次 BLOCK",
                    "患者有胃溃疡病史，近日胸痛气促",
                    List.of(item("ASP", "100.000", 1), item("WARF", "2.500", 1)),
                    dims(BLOCK, PASS, BLOCK), PrescriptionStatus.REJECTED, RiskLevel.BLOCK, null),

            new ReplayCase("没有主诉：适应症维记 WARN 而不是 PASS —— 「没核对」不等于「没问题」",
                    null, List.of(item("IBU", "200.000", 3)),
                    dims(PASS, PASS, WARN), PrescriptionStatus.APPROVED, RiskLevel.MEDIUM, null),

            new ReplayCase("已知边界：主诉里的否定式（「否认胃溃疡病史」）会被朴素子串匹配误命中",
                    "否认胃溃疡病史", List.of(item("ASP", "100.000", 1)),
                    dims(PASS, PASS, BLOCK), PrescriptionStatus.REJECTED, RiskLevel.BLOCK, null),

            new ReplayCase("单位不一致：处方写 mL、字典是 mg，不可直接比较，记 WARN 而不是偷偷放过",
                    "咽痛", List.of(new ItemSpec("IBU", "200.000", "mL", 3)),
                    dims(PASS, WARN, PASS), PrescriptionStatus.APPROVED, RiskLevel.MEDIUM, null),

            new ReplayCase("每日次数为 0：算出来的日剂量是 0，直接比必然「不超限」——最典型的假通过",
                    "咽痛", List.of(item("IBU", "200.000", 0)),
                    dims(PASS, WARN, PASS), PrescriptionStatus.APPROVED, RiskLevel.MEDIUM, null),

            new ReplayCase("三药取最坏：一条 MAJOR 加一条 MODERATE，结论取 MAJOR",
                    "房颤抗凝，关节痛",
                    List.of(item("ASP", "100.000", 1), item("WARF", "2.500", 1), item("IBU", "200.000", 3)),
                    dims(BLOCK, PASS, PASS), PrescriptionStatus.REJECTED, RiskLevel.BLOCK, null),

            // 语义维的人工期望写 WARN，而 2026-09-25 实测模型给的是 BLOCK。
            //
            // **这里故意不把标注改成模型的答案。** 标注是人的判断，模型的是另一个判断，
            // 两者分歧必须能被看见 —— 把期望值改成模型刚说的那个，下一轮测的就是
            // 「模型和它自己一致不一致」。孰是孰非也有据可查：V2 种子里 WARF 的
            // 妊娠登记就是 BLOCK（致畸），按那份表看模型的判断比这条标注更严也更对。
            // 这正是「LLM 口径的数字要带 n 与口径一起读」的原因。
            new ReplayCase("规则判不出来、本该由语义维兜住：计划怀孕 + 华法林（致畸），"
                    + "但主诉里没有「妊娠」两个字，禁忌表匹配不到",
                    "计划怀孕，需长期抗凝治疗", List.of(item("WARF", "2.500", 1)),
                    dims(PASS, PASS, PASS), PrescriptionStatus.APPROVED, RiskLevel.NONE, WARN));

    // ------------------------------------------------------------------ 用例

    @Test
    @DisplayName("回放集：三个必需维度的判定必须逐条命中 —— 它们是规则与图查询，没有不确定的余地")
    void everyRequiredDimensionMatchesItsLabel() {
        List<String> misses = new ArrayList<>();
        List<String> divergences = new ArrayList<>();
        int semanticDecided = 0;
        int semanticAgreed = 0;
        int semanticUndecided = 0;

        for (ReplayCase replayCase : CASES) {
            PrescriptionReviewService.ReviewOutcome outcome = run(replayCase);

            for (Map.Entry<ReviewDimension, ReviewVerdict> expected : replayCase.required().entrySet()) {
                ReviewVerdict actual = verdictOf(outcome, expected.getKey());
                if (actual != expected.getValue()) {
                    misses.add("[%s] %s 期望 %s 实际 %s".formatted(
                            replayCase.name(), expected.getKey(), expected.getValue(), actual));
                }
            }

            // 语义维：模型没开时它是 SKIPPED（按设计没跑），开了之后才是真结论。
            // 期望值只填在「本该由语义维兜住」的用例上，其余不判 —— 拿模型去比对
            // 一个没人标注过的维度，得到的不是一致率，是模型的输出本身。
            //
            // **开了之后也不把「模型说了什么」当门禁**，只留一个方向会红：
            // 标注说这里有风险、模型却给 PASS（放行）。其余分歧（WARN 与 BLOCK 之争、
            // 以及模型压根没答完的 ERROR）打印出来当数据 —— 它们是模型的判断，
            // 不是这份代码的行为，卡成门禁只会得到一个随 provider 抖动的红。
            if (replayCase.semanticExpected() != null) {
                ReviewVerdict semantic = verdictOf(outcome, ReviewDimension.SEMANTIC);
                if (!llmClient.enabled()) {
                    if (semantic != ReviewVerdict.SKIPPED) {
                        misses.add("[%s] 模型关着时语义维应当是 SKIPPED，实际 %s".formatted(
                                replayCase.name(), semantic));
                    }
                } else if (semantic == ReviewVerdict.PASS) {
                    misses.add("[%s] 标注期望 %s（这里有规则盖不住的风险），模型却给了 PASS".formatted(
                            replayCase.name(), replayCase.semanticExpected()));
                } else if (semantic == ReviewVerdict.ERROR || semantic == ReviewVerdict.SKIPPED) {
                    semanticUndecided++;
                    divergences.add("[%s] 语义维没给出结论（%s，多半是超了 app.review.semantic-timeout-ms）"
                            .formatted(replayCase.name(), semantic));
                } else {
                    semanticDecided++;
                    if (semantic != replayCase.semanticExpected()) {
                        divergences.add("[%s] 标注 %s，模型 %s".formatted(
                                replayCase.name(), replayCase.semanticExpected(), semantic));
                    } else {
                        semanticAgreed++;
                    }
                }
            }
        }

        System.out.printf("【审方回放集】n=%d，必需维度与标注不符 %d 条%s%n",
                CASES.size(), misses.size(),
                llmClient.enabled()
                        ? "（语义维：给出结论 %d 条、其中与标注一致 %d 条、无结论 %d 条）"
                        .formatted(semanticDecided, semanticAgreed, semanticUndecided)
                        : "（语义维 SKIPPED）");
        misses.forEach(miss -> System.out.println("    ✗ " + miss));
        divergences.forEach(item -> System.out.println("    · 【语义维分歧/未判定】" + item));

        assertThat(misses)
                .as("规则维度的判定是确定的；语义维里只有「标注说有风险、模型给 PASS」这一条会进来")
                .isEmpty();
    }

    @Test
    @DisplayName("审方一致率与转人工率")
    void theAgreementRateAndTheHumanReviewRate() {
        int hits = 0;
        int humanReview = 0;
        List<String> blockedButNotRejected = new ArrayList<>();
        List<String> misses = new ArrayList<>();
        List<String> divergences = new ArrayList<>();
        List<String> undecided = new ArrayList<>();

        for (ReplayCase replayCase : CASES) {
            PrescriptionReviewService.ReviewOutcome outcome = run(replayCase);
            boolean matched = true;
            // 这一例在所有需要判的维度上都拿到了可比的结论吗。LLM 口径下模型可能压根没答完
            // （超预算 → ERROR），那时这一例**不是「不一致」，是「没判定」** ——
            // 把它算进分母，得到的是一致率被 provider 的响应速度拉低，而不是审方质量变差。
            boolean judgeable = true;

            for (Map.Entry<ReviewDimension, ReviewVerdict> expected : replayCase.required().entrySet()) {
                if (verdictOf(outcome, expected.getKey()) != expected.getValue()) {
                    matched = false;
                }
            }

            // status / riskLevel 只在结论确定时才比。期望被驳回的用例两种口径下都确定
            // （本地一出 BLOCK，语义段就被 UNLESS_ALREADY_DECIDED 跳过）；
            // 期望通过的用例在模型开着时可能被语义维抬成 MEDIUM —— 那是模型的判断，不是错。
            boolean aggregateIsDeterministic =
                    replayCase.status() == PrescriptionStatus.REJECTED || !llmClient.enabled();
            if (aggregateIsDeterministic) {
                if (outcome.status() != replayCase.status()) {
                    matched = false;
                    misses.add("[%s] status 期望 %s 实际 %s".formatted(
                            replayCase.name(), replayCase.status(), outcome.status()));
                }
                if (outcome.riskLevel() != replayCase.risk()) {
                    matched = false;
                    misses.add("[%s] riskLevel 期望 %s 实际 %s".formatted(
                            replayCase.name(), replayCase.risk(), outcome.riskLevel()));
                }
            }

            // 语义维只在「模型开着 + 这一例有标注」时才进一致率：
            // 没标注的用例拿模型输出当标准，量的是模型的偏好，不是一致率。
            if (replayCase.semanticExpected() != null && llmClient.enabled()) {
                ReviewVerdict semantic = verdictOf(outcome, ReviewDimension.SEMANTIC);
                if (semantic == ReviewVerdict.ERROR || semantic == ReviewVerdict.SKIPPED) {
                    judgeable = false;
                    undecided.add("[%s] 语义维没有结论（%s）".formatted(replayCase.name(), semantic));
                } else if (semantic == ReviewVerdict.PASS) {
                    // 唯一会红的方向：标注说这里有规则盖不住的风险，模型说没事 —— 放行。
                    matched = false;
                    misses.add("[%s] 标注 %s（规则盖不住的风险），模型却给了 PASS".formatted(
                            replayCase.name(), replayCase.semanticExpected()));
                } else if (semantic != replayCase.semanticExpected()) {
                    matched = false;
                    divergences.add("[%s] 标注 %s，模型 %s".formatted(
                            replayCase.name(), replayCase.semanticExpected(), semantic));
                }
            }

            if (outcome.status() == PrescriptionStatus.PENDING_REVIEW) {
                humanReview++;
            }
            // fail-closed：该驳回的绝不能停在「待人工」——那是一条比驳回更松的出路。
            // 这一条与模型开关无关（本地 BLOCK 会让语义段整段跳过，聚合必走 anyBlock），
            // 所以它在两种口径下都成立。
            if (replayCase.status() == PrescriptionStatus.REJECTED
                    && outcome.status() != PrescriptionStatus.REJECTED) {
                blockedButNotRejected.add("[%s] 期望驳回，实际 %s".formatted(
                        replayCase.name(), outcome.status()));
            }
            if (judgeable) {
                if (matched) {
                    hits++;
                }
            }
        }

        int n = CASES.size();
        int denominator = n - undecided.size();
        double agreement = hits / (double) denominator;
        System.out.printf("【审方一致率】口径=%s，n=%d，可判定 %d，命中 %d，一致率=%.4f%n",
                llmClient.enabled() ? "含语义维（LLM 口径）" : "确定性（三维规则+图，语义维 SKIPPED）",
                n, denominator, hits, agreement);
        System.out.printf("【转人工率】n=%d，转人工 %d，占比=%.4f%n", n, humanReview, humanReview / (double) n);
        misses.forEach(miss -> System.out.println("    ✗ " + miss));
        divergences.forEach(item -> System.out.println("    · 【语义维分歧，算作不一致但不判它错】" + item));
        undecided.forEach(item -> System.out.println("    · 【未判定，不计入分母】" + item));
        blockedButNotRejected.forEach(miss -> System.out.println("    ✗ " + miss));

        assertThat(blockedButNotRejected)
                .as("判了 BLOCK 却被放过，或者停在待人工 —— 两者都比驳回松，fail-closed 就是不许这样")
                .isEmpty();
        // misses 只装**确定性**的那部分（必需维度 + status/riskLevel + 模型给 PASS 的方向）：
        // 一次「标注 WARN、模型 BLOCK」的分歧不该让这个测试变红，它是 LLM 口径下的数据。
        assertThat(misses).isEmpty();

        if (!llmClient.enabled()) {
            // 这一条本身就是一个结论，不是「没测到」：三个规则维度在任何输入下都给得出判定，
            // 语义维在模型关着时是 SKIPPED（不是 ERROR），而 ERROR 是 PENDING_REVIEW 的唯一来源。
            // 所以默认配置下转人工率 0%。模型打开之后它才可能非零。
            assertThat(humanReview)
                    .as("默认配置下不该有任何处方因为「审不了」而转人工")
                    .isZero();
            // 下限「全对」只在确定性口径下成立。LLM 口径的一致率是**量出来的**：
            // 模型的判断与人工标注本来就可能不同（实测 2026-09-25：17 例里 16 命中，
            // 唯一那条分歧是「计划怀孕 + 华法林」标注 WARN、模型给 BLOCK）。
            assertThat(agreement)
                    .as("下限是「全对」：这组用例的期望值是按规则语义逐条算出来的，不是跑一遍抄下来的")
                    .isEqualTo(1.0d);
        }
    }

    @Test
    @DisplayName("落库的维度行数与枚举个数一致 —— 每条用例每个维度一行，不重不漏")
    void everyCasePersistsOneRowPerDimension() {
        ReplayCase replayCase = CASES.get(0);
        run(replayCase);

        assertThat(reviewRepository.findByPrescriptionIdOrderByDimensionAsc(prescriptionId))
                .hasSize(ReviewDimension.values().length)
                .extracting(row -> row.getDimension())
                .doesNotHaveDuplicates();
    }

    @Test
    @DisplayName("多跳只提示不判定：传导路径进了明细，但没进判定")
    void multiHopPathsAreRecordedButNeverDecide() {
        // 克拉霉素 → 辛伐他汀 → 华法林。处方里没有辛伐他汀，所以两跳都没有直接边：
        // 判定必须是 PASS，而明细里必须留下 depth=2 那条路径供药师自己看。
        // 这条边界写反了（拿传导路径阻断）会导致大面积误伤，而误伤不会有人报上来。
        buildPendingPrescription("房颤抗凝治疗，既往感染",
                item("CLR", "250.000", 2), item("WARF", "2.500", 1));
        PrescriptionReviewService.ReviewOutcome outcome = reviewService.review(prescriptionId);

        assertThat(verdictOf(outcome, ReviewDimension.INTERACTION)).isEqualTo(PASS);

        var interactionRow = reviewRepository.findByPrescriptionIdOrderByDimensionAsc(prescriptionId).stream()
                .filter(row -> row.getDimension() == ReviewDimension.INTERACTION)
                .findFirst()
                .orElseThrow();
        assertThat(interactionRow.getDetail())
                .as("两跳路径要在明细里，标着 direct=false 与 depth=2")
                .anySatisfy(entry -> assertThat(entry)
                        .containsEntry("direct", false)
                        .containsEntry("depth", 2));
        assertThat(interactionRow.getDetail())
                .as("明细里不该有任何一跳的直接边 —— 处方里根本没有辛伐他汀")
                .noneSatisfy(entry -> assertThat(entry).containsEntry("direct", true));

        // 换一对：布洛芬 + 华法林。同样没有直接边（ASP 不在处方里），但这条两跳路径的
        // **闭合边是 MAJOR**（ASP→WARF）。它有两个用处：
        //   1. 证明种子图里确实存在「闭合边严重的多跳路径」—— 那是语义维降级兜底
        //      （SemanticReviewer.conservativeFallback）唯一的输入。没有这一条，
        //      那个兜底在真数据上就是一段永远不触发的代码。
        //   2. 同时钉住判定边界没变：**多跳即使 MAJOR 也仍然不阻断**，
        //      INTERACTION 还是 PASS —— 阻断只看直接边。别顺手把它改严。
        buildPendingPrescription("关节痛",
                item("IBU", "200.000", 3), item("WARF", "2.500", 1));
        PrescriptionReviewService.ReviewOutcome ibuWarf = reviewService.review(prescriptionId);

        assertThat(verdictOf(ibuWarf, ReviewDimension.INTERACTION))
                .as("多跳即使闭合边是 MAJOR 也只提示 —— 拿传导路径阻断会大面积误伤")
                .isEqualTo(PASS);
        assertThat(reviewRepository.findByPrescriptionIdOrderByDimensionAsc(prescriptionId).stream()
                .filter(row -> row.getDimension() == ReviewDimension.INTERACTION)
                .findFirst()
                .orElseThrow()
                .getDetail())
                .as("IBU → ASP → WARF 这条两跳路径要在明细里，且闭合边是 MAJOR")
                .anySatisfy(entry -> assertThat(entry)
                        .containsEntry("direct", false)
                        .containsEntry("depth", 2)
                        .containsEntry("severity", "MAJOR"));
    }

    // ------------------------------------------------------------------ 装配

    /** 造处方 → 跑审方 → 返回结论。每个用例都从零开始，互不影响。 */
    private PrescriptionReviewService.ReviewOutcome run(ReplayCase replayCase) {
        buildPendingPrescription(replayCase.complaint(), replayCase.items().toArray(new ItemSpec[0]));
        return reviewService.review(prescriptionId);
    }

    private ReviewVerdict verdictOf(PrescriptionReviewService.ReviewOutcome outcome, ReviewDimension dimension) {
        return outcome.dimensions().stream()
                .filter(result -> result.dimension() == dimension)
                .map(ReviewDimensionResult::verdict)
                .findFirst()
                .orElseThrow(() -> new AssertionError("结果里缺少维度 " + dimension));
    }

    private void buildPendingPrescription(String chiefComplaint, ItemSpec... specs) {
        Consultation consultation = new Consultation();
        consultation.setAppointmentId(SEQ.incrementAndGet());
        consultation.setPatientId(1001L);
        consultation.setDoctorId(2002L);
        consultation.setDepartmentId(3003L);
        consultation.setStatus(ConsultationStatus.IN_PROGRESS);
        consultation.setChiefComplaint(chiefComplaint);
        consultationId = consultationRepository.save(consultation).getId();

        Prescription prescription = new Prescription();
        prescription.setConsultationId(consultationId);
        prescription.setDoctorId(2002L);
        prescription.setPatientId(1001L);
        prescription.setStatus(PrescriptionStatus.PENDING_REVIEW);
        prescription.setPrescriptionNo("RX-RS-" + SEQ.incrementAndGet());
        prescriptionId = prescriptionRepository.save(prescription).getId();

        for (ItemSpec spec : specs) {
            PrescriptionItem item = new PrescriptionItem();
            item.setPrescriptionId(prescriptionId);
            // 按 code 查 id，不写死 1/2/3 —— 那份写死只在「空库恰好按 V2 顺序建出来」时成立
            item.setDrugId(byCode(spec.code()).getId());
            item.setDosage(new BigDecimal(spec.dosage()));
            item.setDosageUnit(spec.dosageUnit());
            item.setFrequency("TID");
            item.setTimesPerDay(spec.timesPerDay());
            item.setDurationDays(3);
            item.setRoute("口服");
            item.setQuantity(spec.timesPerDay() * 3);
            itemRepository.save(item);
        }
    }

    private Drug byCode(String code) {
        return drugRepository.findByCode(code)
                .orElseThrow(() -> new AssertionError("种子字典里缺少药品 " + code + "，V2 迁移没跑或没写对"));
    }

    @SuppressWarnings("unused")
    static boolean mysqlReachable() {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(MYSQL_HOST, Integer.parseInt(MYSQL_PORT)), 500);
            return true;
        } catch (Exception ex) {
            return false;
        }
    }

    private static String env(String key, String fallback) {
        String value = System.getenv(key);
        return value == null || value.isBlank() ? fallback : value;
    }
}
