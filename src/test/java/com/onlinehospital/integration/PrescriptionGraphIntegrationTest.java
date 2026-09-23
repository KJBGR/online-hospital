package com.onlinehospital.integration;

import com.onlinehospital.domain.entity.Consultation;
import com.onlinehospital.domain.entity.Drug;
import com.onlinehospital.domain.entity.DrugInteraction;
import com.onlinehospital.domain.entity.Prescription;
import com.onlinehospital.domain.entity.PrescriptionItem;
import com.onlinehospital.domain.entity.PrescriptionReview;
import com.onlinehospital.domain.enums.ConsultationStatus;
import com.onlinehospital.domain.enums.InteractionSeverity;
import com.onlinehospital.domain.enums.PrescriptionStatus;
import com.onlinehospital.domain.enums.ReviewDimension;
import com.onlinehospital.domain.enums.ReviewVerdict;
import com.onlinehospital.domain.enums.RiskLevel;
import com.onlinehospital.repository.ConsultationRepository;
import com.onlinehospital.repository.DrugInteractionRepository;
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
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 相互作用有向图 + 多维审方在**真 MySQL** 上的验证。
 *
 * 这一层必须跑真库的原因很具体：
 *   1. {@code findReachableWithin} 是一条 MySQL 8 的递归 CTE，
 *      而且同一个 {@code IN (:drugIds)} 集合参数在**锚点和递归项里各绑一次** ——
 *      这条语句在本项目里从未执行过，参数展开对不对只能跑了才知道。
 *   2. V2 种子迁移里所有建边语句都是 {@code INSERT ... SELECT}，
 *      匹配不到行时**静默插 0 行而 Flyway 报成功**。图是不是真的建起来了，
 *      只有查一遍才算数。
 *   3. 有向图的方向性（奥美拉唑影响氯吡格雷，反过来不成立）是语义的一部分，
 *      用无向图近似在单测里看不出来。
 */
@SpringBootTest
@EnabledIf("mysqlReachable")
class PrescriptionGraphIntegrationTest {

    private static final String MYSQL_HOST = env("MYSQL_HOST", "localhost");
    private static final String MYSQL_PORT = env("MYSQL_PORT", "13306");
    private static final String MYSQL_DB = env("MYSQL_DATABASE", "online_hospital");

    private static final List<String> SEEDED_CODES =
            List.of("ASP", "WARF", "IBU", "CLR", "SIM", "OME", "CLP");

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
    private DrugRepository drugRepository;
    @Autowired
    private DrugInteractionRepository interactionRepository;
    @Autowired
    private ConsultationRepository consultationRepository;
    @Autowired
    private PrescriptionRepository prescriptionRepository;
    @Autowired
    private PrescriptionItemRepository itemRepository;
    @Autowired
    private PrescriptionReviewRepository reviewRepository;
    @Autowired
    private PrescriptionReviewService reviewService;
    @Autowired
    private JdbcTemplate jdbcTemplate;

    private Long consultationId;
    private Long prescriptionId;

    /**
     * 走 JdbcTemplate 而不是仓库：{@code @Modifying} 批量删除和 {@code deleteAll}
     * 都要求当前线程有事务，而 @AfterEach 不在事务里 —— 用仓库写会以
     * TransactionRequiredException 失败，且失败发生在清理阶段，看起来像用例本身挂了。
     */
    @AfterEach
    void cleanUp() {
        if (prescriptionId != null) {
            jdbcTemplate.update("DELETE FROM prescription_review WHERE prescription_id = ?", prescriptionId);
            jdbcTemplate.update("DELETE FROM prescription_item WHERE prescription_id = ?", prescriptionId);
            jdbcTemplate.update("DELETE FROM prescription WHERE id = ?", prescriptionId);
        }
        if (consultationId != null) {
            jdbcTemplate.update("DELETE FROM consultation WHERE id = ?", consultationId);
        }
    }

    @Test
    @DisplayName("V2 种子真的建起了图和字典 —— INSERT ... SELECT 静默插 0 行的话这里会红")
    void theSeededGraphIsActuallyThere() {
        List<Drug> drugs = drugRepository.findByIdIn(drugIds());
        assertThat(drugs).extracting(Drug::getCode).containsExactlyInAnyOrderElementsOf(SEEDED_CODES);

        Long edges = jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM drug_interaction i
                  JOIN drug f ON f.id = i.from_drug_id
                  JOIN drug t ON t.id = i.to_drug_id
                 WHERE f.code IN ('ASP','WARF','IBU','CLR','SIM','OME','CLP')
                   AND t.code IN ('ASP','WARF','IBU','CLR','SIM','OME','CLP')
                """, Long.class);
        assertThat(edges).as("迁移里少写一条边或药品顺序排错，这里就是 4 或更少").isEqualTo(5L);

        // 日上限和禁忌表也要真的落进去了，否则剂量维度全线 WARN
        Drug aspirin = byCode("ASP");
        assertThat(aspirin.getMaxDailyDose()).isEqualByComparingTo("300.000");
        assertThat(aspirin.getDoseUnit()).isEqualTo("mg");
        assertThat(aspirin.getContraindications())
                .anySatisfy(entry -> assertThat(entry).containsEntry("keyword", "胃溃疡"));
    }

    @Test
    @DisplayName("处方内两两相互作用：两端都在集合里才算")
    void findWithinOnlyReturnsEdgesInsideThePrescription() {
        List<DrugInteraction> edges = interactionRepository.findWithin(
                List.of(byCode("CLR").getId(), byCode("SIM").getId(), byCode("WARF").getId()));

        assertThat(edges).hasSize(2);
        assertThat(edges).extracting(DrugInteraction::getMechanism)
                .containsExactlyInAnyOrder("CYP3A4_INHIBITION", "CYP3A4_COMPETITION");
    }

    @Test
    @DisplayName("方向是有意义的：奥美拉唑影响氯吡格雷，反过来查不到")
    void theGraphIsDirected() {
        Long omeprazole = byCode("OME").getId();
        Long clopidogrel = byCode("CLP").getId();

        assertThat(interactionRepository.findByFromDrugId(omeprazole))
                .extracting(DrugInteraction::getToDrugId)
                .contains(clopidogrel);
        // 反向为空是正确的：这条相互作用是单向的。
        // 用无向图近似会让「换掉氯吡格雷」和「换掉奥美拉唑」看起来一样，而临床上该换的是前者。
        assertThat(interactionRepository.findByFromDrugId(clopidogrel)).isEmpty();
    }

    @Test
    @DisplayName("递归 CTE 多跳可达：克拉霉素经辛伐他汀两跳摸到华法林")
    void recursiveCteWalksTwoHops() {
        List<DrugInteractionRepository.InteractionPath> paths = interactionRepository.findReachableWithin(
                List.of(byCode("CLR").getId(), byCode("SIM").getId(), byCode("WARF").getId()), 2);

        // 一跳两条（CLR→SIM、SIM→WARF）+ 两跳一条（CLR→WARF）
        assertThat(paths).hasSize(3);
        assertThat(paths).anySatisfy(path -> {
            assertThat(path.getFromDrugId()).isEqualTo(byCode("CLR").getId());
            assertThat(path.getToDrugId()).isEqualTo(byCode("WARF").getId());
            assertThat(path.getDepth()).isEqualTo(2);
        });
    }

    @Test
    @DisplayName("maxDepth 是上限而不是建议：给 1 就走不出去两跳")
    void maxDepthActuallyBoundsTheRecursion() {
        List<DrugInteractionRepository.InteractionPath> paths = interactionRepository.findReachableWithin(
                List.of(byCode("CLR").getId(), byCode("SIM").getId(), byCode("WARF").getId()), 1);

        assertThat(paths).isNotEmpty();
        assertThat(paths).allSatisfy(path -> assertThat(path.getDepth()).isEqualTo(1));
    }

    @Test
    @DisplayName("端到端：阿司匹林 + 华法林、主诉含胃溃疡 → 相互作用与适应症双双阻断，处方被驳回")
    void aDangerousPrescriptionIsRejectedEndToEnd() {
        buildPendingPrescription("患者有胃溃疡病史，近日胸痛气促",
                item("ASP", "100.000", 1), item("WARF", "2.500", 1));

        PrescriptionReviewService.ReviewOutcome outcome = reviewService.review(prescriptionId);

        assertThat(outcome.status()).isEqualTo(PrescriptionStatus.REJECTED);
        assertThat(outcome.riskLevel()).isEqualTo(RiskLevel.BLOCK);
        assertThat(verdict(outcome, ReviewDimension.INTERACTION)).isEqualTo(ReviewVerdict.BLOCK);
        // 阿司匹林的禁忌表里有「胃溃疡」，主诉里也有
        assertThat(verdict(outcome, ReviewDimension.INDICATION)).isEqualTo(ReviewVerdict.BLOCK);

        Map<String, Object> row = jdbcTemplate.queryForMap(
                "SELECT status, risk_level, review_summary FROM prescription WHERE id = ?", prescriptionId);
        assertThat(row.get("status")).isEqualTo("REJECTED");
        assertThat(row.get("risk_level")).isEqualTo("BLOCK");
        assertThat(String.valueOf(row.get("review_summary"))).contains("INTERACTION=BLOCK");

        // 每个维度各落一行，唯一键不允许重号
        List<PrescriptionReview> rows = reviewRepository.findByPrescriptionIdOrderByDimensionAsc(prescriptionId);
        assertThat(rows)
                .extracting(PrescriptionReview::getDimension)
                .containsExactlyInAnyOrder(ReviewDimension.INTERACTION, ReviewDimension.DOSAGE,
                        ReviewDimension.INDICATION, ReviewDimension.SEMANTIC);

        // 语义维度落的是 SKIPPED 而不是 ERROR：测试环境没有配模型（app.llm.enabled 默认 false），
        // 「模型按设计没跑」与「模型调挂了」在库里必须是两行不同的字。
        assertThat(rows).filteredOn(r -> r.getDimension() == ReviewDimension.SEMANTIC)
                .singleElement()
                .extracting(PrescriptionReview::getVerdict)
                .isEqualTo(ReviewVerdict.SKIPPED);
    }

    @Test
    @DisplayName("端到端：安全的处方正常通过，剂量与相互作用都不误报")
    void aSafePrescriptionIsApproved() {
        // 布洛芬 200mg × 3 = 600 / 1200 = 0.5；主诉不含胃溃疡；处方内只有一种药，没有边
        buildPendingPrescription("发热三天，咽痛", item("IBU", "200.000", 3));

        PrescriptionReviewService.ReviewOutcome outcome = reviewService.review(prescriptionId);

        assertThat(outcome.status()).isEqualTo(PrescriptionStatus.APPROVED);
        assertThat(outcome.riskLevel()).isEqualTo(RiskLevel.NONE);
        assertThat(verdict(outcome, ReviewDimension.INTERACTION)).isEqualTo(ReviewVerdict.PASS);
        assertThat(verdict(outcome, ReviewDimension.DOSAGE)).isEqualTo(ReviewVerdict.PASS);
        assertThat(verdict(outcome, ReviewDimension.INDICATION)).isEqualTo(ReviewVerdict.PASS);
    }

    @Test
    @DisplayName("端到端：剂量维自己就能阻断，且不误伤相互作用维度")
    void dosageAloneCanBlock() {
        // 华法林 5mg × 3 = 15 / 10 = 1.5 倍日上限
        buildPendingPrescription("房颤抗凝治疗", item("WARF", "5.000", 3));

        PrescriptionReviewService.ReviewOutcome outcome = reviewService.review(prescriptionId);

        assertThat(verdict(outcome, ReviewDimension.DOSAGE)).isEqualTo(ReviewVerdict.BLOCK);
        assertThat(verdict(outcome, ReviewDimension.INTERACTION)).isEqualTo(ReviewVerdict.PASS);
        assertThat(outcome.status()).isEqualTo(PrescriptionStatus.REJECTED);
    }

    @Test
    @DisplayName("重审同一个处方不会撞唯一键，旧结论被覆盖而不是追加")
    void reReviewingReplacesThePreviousVerdicts() {
        buildPendingPrescription("发热三天，咽痛", item("IBU", "200.000", 3));
        reviewService.review(prescriptionId);

        // 医生改方后重新送审：处方回到 PENDING_REVIEW，再跑一次
        jdbcTemplate.update("UPDATE prescription SET status = 'PENDING_REVIEW' WHERE id = ?", prescriptionId);
        jdbcTemplate.update("UPDATE prescription_item SET dosage = 400.000 WHERE prescription_id = ?", prescriptionId);
        reviewService.review(prescriptionId);

        // 每维一行。按枚举个数断言而不是写死数字 —— 后者会在加维度时变成假红，
        // 而真出「插两次」这个 bug 时行数会翻倍，两种写法都抓得住。
        List<PrescriptionReview> rows = reviewRepository.findByPrescriptionIdOrderByDimensionAsc(prescriptionId);
        assertThat(rows).hasSize(ReviewDimension.values().length);
        assertThat(rows).extracting(PrescriptionReview::getDimension).doesNotHaveDuplicates();
    }

    private ReviewVerdict verdict(PrescriptionReviewService.ReviewOutcome outcome, ReviewDimension dimension) {
        return outcome.dimensions().stream()
                .filter(r -> r.dimension() == dimension)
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
        prescription.setPrescriptionNo("RX-IT-" + SEQ.incrementAndGet());
        prescriptionId = prescriptionRepository.save(prescription).getId();

        for (ItemSpec spec : specs) {
            PrescriptionItem item = new PrescriptionItem();
            item.setPrescriptionId(prescriptionId);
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

    private record ItemSpec(String code, String dosage, String dosageUnit, int timesPerDay) {
    }

    /** 剂量一律用 mg，与种子字典的 dose_unit 对齐 —— 单位不一致剂量维度会记 WARN 而不是比对。 */
    private static ItemSpec item(String code, String dosageMg, int timesPerDay) {
        return new ItemSpec(code, dosageMg, "mg", timesPerDay);
    }

    private Drug byCode(String code) {
        return drugRepository.findByCode(code)
                .orElseThrow(() -> new AssertionError("种子字典里缺少药品 " + code + "，V2 迁移没跑或没写对"));
    }

    private List<Long> drugIds() {
        return SEEDED_CODES.stream().map(code -> byCode(code).getId()).toList();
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
