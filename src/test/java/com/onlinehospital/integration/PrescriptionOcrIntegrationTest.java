package com.onlinehospital.integration;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.onlinehospital.ai.LlmClient;
import com.onlinehospital.common.BizException;
import com.onlinehospital.common.ErrorCode;
import com.onlinehospital.domain.entity.Consultation;
import com.onlinehospital.domain.entity.PrescriptionOcr;
import com.onlinehospital.domain.enums.ConsultationStatus;
import com.onlinehospital.domain.enums.OcrStatus;
import com.onlinehospital.domain.enums.UserRole;
import com.onlinehospital.repository.ConsultationRepository;
import com.onlinehospital.repository.DrugRepository;
import com.onlinehospital.repository.PrescriptionOcrRepository;
import com.onlinehospital.security.CurrentUser;
import com.onlinehospital.service.ocr.LocalImageStore;
import com.onlinehospital.service.ocr.PrescriptionImage;
import com.onlinehospital.service.ocr.PrescriptionOcrService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 处方 OCR 在**真 MySQL** 上跑一遍。
 *
 * 单测用的是 Mockito 替身仓储，它记住了「存进去什么」，所以下面这几件事它**天然证明不了**：
 * <ol>
 *   <li>{@code extracted} 是 MySQL 的 JSON 列。Hibernate 写进去的到底是一段真 JSON，
 *       还是被序列化成字符串的 JSON，只有在真库上用 {@code JSON_TYPE} 看一眼才算数 ——
 *       后者读回来时仍然能被 Jackson 解析，两种存法在单测里长得一模一样。</li>
 *   <li>{@code raw_text} 是 TEXT（65535 <b>字节</b>）。8000 个中文字的往返会不会被截断、
 *       会不会变成问号，取决于列的真实字符集 —— 而 latin1 下的截断**不报错**。</li>
 *   <li>{@code created_at} 由数据库的 {@code DEFAULT CURRENT_TIMESTAMP(3)} 填，实体上是
 *       {@code insertable=false}：写完那一刻内存里的实体有没有值，是 Hibernate 的行为，
 *       不是我们的代码，只有真库能回答。</li>
 *   <li>缓存查询是派生方法（方法名 → 语句），参数展开、CHAR(64) 的等值比较、
 *       枚举落 VARCHAR 的写法，都要真执行一次才知道。</li>
 * </ol>
 *
 * <b>模型调用是替身。</b> 这一层要验的是存储与查询；模型到底会不会读处方，
 * 由 {@code OcrModelProbeTest} 用真 token 单独验（那条必须花钱，所以带环境变量闸门）。
 */
@SpringBootTest
@EnabledIf("mysqlReachable")
class PrescriptionOcrIntegrationTest {

    private static final String MYSQL_HOST = env("MYSQL_HOST", "localhost");
    private static final String MYSQL_PORT = env("MYSQL_PORT", "13306");
    private static final String MYSQL_DB = env("MYSQL_DATABASE", "online_hospital");

    private static final Long PATIENT_ID = 910_001L;
    private static final Long OTHER_PATIENT_ID = 910_002L;
    private static final Long DOCTOR_ID = 920_001L;
    private static final Long OTHER_DOCTOR_ID = 920_002L;
    private static final Long PHARMACIST_ID = 940_004L;
    private static final Long DEPARTMENT_ID = 3003L;

    private static final String OCR_MODEL = "qwen-vl-integration-test";
    private static final long MAX_IMAGE_BYTES = 5_242_880L;
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final String GOOD_ANSWER = """
            {"readable":true,"diagnosis":"急性上呼吸道感染","rawText":"Rp: Amoxicillin 0.5g tid 7d",
             "drugs":[{"name":"阿莫西林胶囊","spec":"0.25g","dosage":0.5,"dosageUnit":"g",
                       "timesPerDay":3,"durationDays":7,"route":"口服","quantity":21}]}
            """;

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
    private PrescriptionOcrRepository ocrRepository;
    @Autowired
    private DrugRepository drugRepository;
    @Autowired
    private ConsultationRepository consultationRepository;
    @Autowired
    private JdbcTemplate jdbcTemplate;

    @TempDir
    Path storageDir;

    /** 模型侧替身：这一层不验识别能力，只验「模型说了什么」怎么落库与怎么读回来。 */
    private final LlmClient llmClient = mock(LlmClient.class);

    private PrescriptionOcrService service;
    private Long consultationId;

    @BeforeEach
    void setUp() {
        service = new PrescriptionOcrService(llmClient, ocrRepository, drugRepository,
                consultationRepository, new LocalImageStore(storageDir.toString()),
                MAX_IMAGE_BYTES, OCR_MODEL);
    }

    /**
     * 清理走 JdbcTemplate：{@code prescription_ocr} 没有外键，按 patient_id 删就够。
     * 用仓库删会要求当前线程有事务，而 @AfterEach 不在事务里 —— 那会以
     * TransactionRequiredException 失败，且发生在清理阶段，看起来像用例本身挂了。
     */
    @AfterEach
    void cleanUp() {
        jdbcTemplate.update("DELETE FROM prescription_ocr WHERE patient_id IN (?, ?)", PATIENT_ID, OTHER_PATIENT_ID);
        if (consultationId != null) {
            jdbcTemplate.update("DELETE FROM consultation WHERE id = ?", consultationId);
            consultationId = null;
        }
    }

    @Test
    @DisplayName("响应里的创建时间是数据库填的那个值 —— 内存里的实体上它是 null")
    void theResponseCarriesTheTimestampTheDatabaseGenerated() {
        givenModelSays(GOOD_ANSWER);

        PrescriptionOcrService.OcrResult result =
                service.recognize(PATIENT_ID, null, PrescriptionImage.withText("RX-1"));

        PrescriptionOcr inDatabase = ocrRepository.findById(result.view().id()).orElseThrow();
        assertThat(inDatabase.getCreatedAt())
                .as("库里的值非空，但 insertable=false 意味着它不在内存里的那份实体上")
                .isNotNull();
        assertThat(result.view().createdAt())
                .as("不回读一次的话，这里恒为 null，而库里的时间戳一直都在")
                .isEqualTo(inDatabase.getCreatedAt());

        // 与「再查一次」拿到的值逐毫秒相同：响应里的不是另一个时钟算出来的
        LocalDateTime queried = jdbcTemplate.queryForObject(
                "SELECT created_at FROM prescription_ocr WHERE id = ?", LocalDateTime.class, result.view().id());
        assertThat(result.view().createdAt()).isEqualTo(queried);
    }

    @Test
    @DisplayName("模型的输出在 JSON 列里是 JSON，不是被序列化成字符串的 JSON")
    void theModelOutputIsReallyStoredAsJson() {
        givenModelSays(GOOD_ANSWER);

        PrescriptionOcrService.OcrResult result =
                service.recognize(PATIENT_ID, null, PrescriptionImage.withText("RX-2"));

        // JSON_TYPE 是唯一能分清这两种存法的地方：存成字符串时 JSON_EXTRACT 取出来的是 STRING，
        // 而那种值读回来时 Jackson 照样能解析 —— 单测与 Mockito 替身都发现不了。
        assertThat(jsonTypeOf(result.view().id(), "$.drugs")).isEqualTo("ARRAY");
        assertThat(jsonTypeOf(result.view().id(), "$.drugs[0].timesPerDay")).isEqualTo("INTEGER");
        assertThat(jsonTypeOf(result.view().id(), "$.drugs[0].name")).isEqualTo("STRING");
        assertThat(jsonTypeOf(result.view().id(), "$.readable")).isEqualTo("BOOLEAN");

        // 从库里重新读一遍再解读：这条是「存进去 → 读出来 → 还能解析」的完整往返
        PrescriptionOcrService.OcrView reloaded = service.find(result.view().id(), patient(PATIENT_ID));
        assertThat(reloaded.parseError()).as("存的时候能解析，读的时候必须也能").isNull();
        assertThat(reloaded.diagnosis()).isEqualTo("急性上呼吸道感染");
        assertThat(reloaded.drugs()).hasSize(1);
        assertThat(reloaded.drugs().get(0).name()).isEqualTo("阿莫西林胶囊");
        assertThat(reloaded.drugs().get(0).dosage()).isEqualByComparingTo("0.5");
        assertThat(reloaded.drugs().get(0).timesPerDay()).isEqualTo(3);
    }

    @Test
    @DisplayName("8000 个中文字的原文在 TEXT 列里逐字往返 —— 按字节算是 24KB，离 64KB 还远")
    void eightThousandChineseCharactersSurviveTheTextColumn() {
        String rawText = "处方原文".repeat(2_000);
        assertThat(rawText).hasSize(8_000);
        givenModelSays("{\"readable\":true,\"rawText\":\"" + rawText + "\",\"drugs\":[]}");

        PrescriptionOcrService.OcrResult result =
                service.recognize(PATIENT_ID, null, PrescriptionImage.withText("RX-3"));

        String stored = jdbcTemplate.queryForObject(
                "SELECT raw_text FROM prescription_ocr WHERE id = ?", String.class, result.view().id());
        assertThat(stored).as("超长会被静默截断在列上限上").isEqualTo(rawText);
        assertThat(result.view().rawText()).isEqualTo(rawText);

        // 列非 utf8mb4 时中文会被写成问号，而且**不报错** —— 所以字符集本身也要断言
        assertThat(jdbcTemplate.queryForObject("""
                SELECT CHARACTER_SET_NAME FROM information_schema.COLUMNS
                 WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'prescription_ocr'
                   AND COLUMN_NAME = 'raw_text'
                """, String.class)).isEqualTo("utf8mb4");
    }

    @Test
    @DisplayName("同一张图第二次上传命中缓存：不写新行、不再调模型")
    void theSameImageIsOnlyRecognizedOnce() {
        givenModelSays(GOOD_ANSWER);
        byte[] image = PrescriptionImage.withText("RX-SAME");

        PrescriptionOcrService.OcrResult first = service.recognize(PATIENT_ID, null, image);
        PrescriptionOcrService.OcrResult second = service.recognize(PATIENT_ID, null, image);

        assertThat(first.reused()).isFalse();
        assertThat(second.reused()).isTrue();
        assertThat(second.view().id()).isEqualTo(first.view().id());
        assertThat(rowCount(PATIENT_ID)).as("复用是一次读，不是一次识别").isEqualTo(1);
        verify(llmClient, times(1)).chatJsonWithImage(anyString(), anyString(), any(), anyString(), anyString());
    }

    @Test
    @DisplayName("识别失败不会毁掉重试：FAILED 的记录不被当成可复用的结果")
    void aFailedRecognitionDoesNotPoisonTheRetry() {
        givenModelSays("{\"readable\":false,\"rawText\":\"图片模糊，看不清药名\"}");
        byte[] image = PrescriptionImage.withText("RX-RETRY");

        assertThatThrownBy(() -> service.recognize(PATIENT_ID, null, image))
                .isInstanceOfSatisfying(BizException.class,
                        ex -> assertThat(ex.errorCode()).isEqualTo(ErrorCode.OCR_FAILED));

        givenModelSays(GOOD_ANSWER);
        PrescriptionOcrService.OcrResult retry = service.recognize(PATIENT_ID, null, image);

        assertThat(retry.reused()).as("复用只认 SUCCEEDED —— 否则第一次遇到网关 5xx 就再也传不上来了")
                .isFalse();
        assertThat(retry.view().status()).isEqualTo(OcrStatus.SUCCEEDED);
        assertThat(statusesOf(PATIENT_ID)).containsExactly(OcrStatus.FAILED, OcrStatus.SUCCEEDED);
    }

    @Test
    @DisplayName("历史按时间倒序；同一毫秒的两条按 id 兜底，顺序不交给存储引擎")
    void historyPutsTheNewestFirstAndBreaksTiesOnId() {
        long older = insertRawRow(PATIENT_ID, "2026-01-01 10:00:00.500");
        long sameMillisecond = insertRawRow(PATIENT_ID, "2026-01-01 10:00:00.500");
        long newest = insertRawRow(PATIENT_ID, "2026-01-01 10:00:00.501");

        List<Long> ids = service.historyOf(PATIENT_ID, patient(PATIENT_ID)).stream()
                .map(PrescriptionOcrService.OcrView::id).toList();

        assertThat(ids).containsExactly(newest, sameMillisecond, older);
    }

    @Test
    @DisplayName("可见性：患者本人、接诊医生、药师看得到；别的医生与别的患者看不到（报 404 不是 403）")
    void visibilityFollowsTheConsultation() {
        consultationId = newConsultation();
        givenModelSays(GOOD_ANSWER);
        PrescriptionOcrService.OcrResult result =
                service.recognize(PATIENT_ID, consultationId, PrescriptionImage.withText("RX-4"));
        Long id = result.view().id();

        assertThat(service.find(id, patient(PATIENT_ID)).id()).isEqualTo(id);
        assertThat(service.find(id, new CurrentUser(DOCTOR_ID, UserRole.DOCTOR)).id()).isEqualTo(id);
        assertThat(service.find(id, new CurrentUser(PHARMACIST_ID, UserRole.PHARMACIST)).id()).isEqualTo(id);

        assertThatThrownBy(() -> service.find(id, new CurrentUser(OTHER_DOCTOR_ID, UserRole.DOCTOR)))
                .as("报 404 而不是 403：403 等于确认了「这条记录在，只是不给你看」")
                .isInstanceOfSatisfying(BizException.class,
                        ex -> assertThat(ex.errorCode()).isEqualTo(ErrorCode.NOT_FOUND));
        assertThatThrownBy(() -> service.find(id, patient(OTHER_PATIENT_ID)))
                .isInstanceOfSatisfying(BizException.class,
                        ex -> assertThat(ex.errorCode()).isEqualTo(ErrorCode.NOT_FOUND));
    }

    // ---------------------------------------------------------------- 辅助

    private void givenModelSays(String json) {
        try {
            JsonNode node = MAPPER.readTree(json);
            when(llmClient.chatJsonWithImage(anyString(), anyString(), any(), anyString(), anyString()))
                    .thenReturn(node);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("用例里的 JSON 不合法", ex);
        }
    }

    private Long newConsultation() {
        Consultation consultation = new Consultation();
        consultation.setAppointmentId(SEQ.incrementAndGet());
        consultation.setPatientId(PATIENT_ID);
        consultation.setDoctorId(DOCTOR_ID);
        consultation.setDepartmentId(DEPARTMENT_ID);
        consultation.setStatus(ConsultationStatus.IN_PROGRESS);
        consultation.setChiefComplaint("咽痛 3 天");
        return consultationRepository.save(consultation).getId();
    }

    /**
     * 直插一行并指定 {@code created_at}。
     *
     * 走 JDBC 而不是仓库，是因为要造的正是「同一毫秒两行」这个时间点 ——
     * 靠连续调用两次 save 去撞同一毫秒是做不出来的（也做不稳）。
     *
     * 回读主键靠 {@code image_ref} 而不是 {@code LAST_INSERT_ID()}：后者是**连接**级的，
     * 而 JdbcTemplate 这两次调用未必落在同一条连接上。
     */
    private long insertRawRow(Long patientId, String createdAt) {
        String ref = "it/" + SEQ.incrementAndGet();
        jdbcTemplate.update("""
                INSERT INTO prescription_ocr
                       (patient_id, image_ref, image_sha256, status, model, created_at)
                VALUES (?, ?, ?, 'SUCCEEDED', ?, ?)
                """, patientId, ref, shaSlot(), OCR_MODEL, createdAt);
        return jdbcTemplate.queryForObject(
                "SELECT id FROM prescription_ocr WHERE image_ref = ?", Long.class, ref);
    }

    /** CHAR(64) 列；这里只是要个不冲突的定长值，内容不重要。 */
    private static String shaSlot() {
        return "%064x".formatted(SEQ.incrementAndGet());
    }

    private String jsonTypeOf(Long id, String path) {
        return jdbcTemplate.queryForObject(
                "SELECT JSON_TYPE(JSON_EXTRACT(extracted, ?)) FROM prescription_ocr WHERE id = ?",
                String.class, path, id);
    }

    private int rowCount(Long patientId) {
        return jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM prescription_ocr WHERE patient_id = ?", Integer.class, patientId);
    }

    private List<OcrStatus> statusesOf(Long patientId) {
        List<String> raw = jdbcTemplate.queryForList(
                "SELECT status FROM prescription_ocr WHERE patient_id = ? ORDER BY id", String.class, patientId);
        List<OcrStatus> statuses = new ArrayList<>(raw.size());
        raw.forEach(value -> statuses.add(OcrStatus.valueOf(value)));
        return statuses;
    }

    private static CurrentUser patient(Long patientId) {
        return new CurrentUser(patientId, UserRole.PATIENT);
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
