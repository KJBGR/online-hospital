package com.onlinehospital.service.ocr;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.onlinehospital.ai.LlmClient;
import com.onlinehospital.ai.LlmUnavailableException;
import com.onlinehospital.common.BizException;
import com.onlinehospital.common.ErrorCode;
import com.onlinehospital.domain.entity.Consultation;
import com.onlinehospital.domain.entity.Drug;
import com.onlinehospital.domain.entity.PrescriptionOcr;
import com.onlinehospital.domain.enums.OcrStatus;
import com.onlinehospital.domain.enums.UserRole;
import com.onlinehospital.repository.ConsultationRepository;
import com.onlinehospital.repository.DrugRepository;
import com.onlinehospital.repository.PrescriptionOcrRepository;
import com.onlinehospital.security.CurrentUser;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;

import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 识别流程：幂等、失败落库、对码、可见性。
 *
 * 这个测试类真正要守住的是**「失败不会变成空结果」**这一条：模型没认出来、
 * 输出解读不了、连模型都调不通 —— 三条路径都必须以异常结束并留下 FAILED 记录，
 * 任何一条被写成「返回一个 drugs 为空的成功」，调用方就会把它读成
 * 「这张处方上没有药」。处方场景里没有比这更贵的一次静默。
 *
 * 另一条是**顺序**：PENDING 行必须在调模型之前落库。反过来的话，进程在模型调用期间
 * 被杀就什么都不留，而「有几张图卡在半路」正是排障时最想知道的数。
 */
@ExtendWith(MockitoExtension.class)
class PrescriptionOcrServiceTest {

    private static final Long PATIENT_ID = 7L;
    private static final Long CONSULTATION_ID = 5L;
    private static final String OCR_MODEL = "qwen-vl-test";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final String GOOD_ANSWER = """
            {"readable":true,"diagnosis":"急性上呼吸道感染","rawText":"Rp: 阿莫西林胶囊 0.5g tid 7d",
             "drugs":[{"name":"阿莫西林胶囊","spec":"0.25g","dosage":0.5,"dosageUnit":"g",
                       "timesPerDay":3,"durationDays":7,"route":"口服","quantity":21}]}
            """;

    @Mock
    private LlmClient llmClient;
    @Mock
    private PrescriptionOcrRepository ocrRepository;
    @Mock
    private DrugRepository drugRepository;
    @Mock
    private ConsultationRepository consultationRepository;

    @TempDir
    Path storageDir;

    /** 每次 save 时的状态**快照**。同一个实例会被保存两次（PENDING 之后改成终态），存引用只会看到终态。 */
    private final List<OcrStatus> savedStatuses = new ArrayList<>();

    /** 保存过的行。注意它们**会被后续流程改**，要看某一次保存时的样子请用 savedStatuses。 */
    private final List<PrescriptionOcr> savedRows = new ArrayList<>();
    private final Map<Long, PrescriptionOcr> rowsById = new LinkedHashMap<>();
    private final AtomicLong ids = new AtomicLong(1);

    private PrescriptionOcrService service;

    @BeforeEach
    void setUp() {
        service = new PrescriptionOcrService(llmClient, ocrRepository, drugRepository,
                consultationRepository, new LocalImageStore(storageDir.toString()),
                5_242_880L, OCR_MODEL);

        // 这两条桩是 lenient 的，因为它们只对「走完整条流程」的那批用例有意义：
        // 入参校验失败与可见性那批用例**不该**碰到仓储，断言恰恰是 verifyNoInteractions。
        // 普通桩在严格模式下会因为这些用例没用上而报 UnnecessaryStubbing。
        //
        // save 用 thenAnswer 补主键：库里的 id 是自增的，替身不补的话每条记录的 id 都是 null，
        // 而 id 是「复用命中哪条」「失败记录是哪条」这些断言的落点。
        lenient().when(ocrRepository.save(any(PrescriptionOcr.class))).thenAnswer(invocation -> {
            PrescriptionOcr row = invocation.getArgument(0);
            if (row.getId() == null) {
                row.setId(ids.getAndIncrement());
            }
            savedStatuses.add(row.getStatus());
            savedRows.add(row);
            rowsById.put(row.getId(), row);
            return row;
        });
        // 替身也要像仓储一样「存进去就读得回来」：识别成功后有一次回读拿数据库生成的列，
        // 少了这条桩，每个成功用例都会走到「刚写完却读不到」的兜底分支并刷一行 WARN ——
        // 那是**异常**路径的日志，淹没在正常用例里就没人看得见了。
        lenient().when(ocrRepository.findById(anyLong()))
                .thenAnswer(invocation -> Optional.ofNullable(rowsById.get(invocation.getArgument(0))));
        // 默认「字典里没有这个药名」。Mockito 对 Page 这类返回类型给的是 null，
        // 不铺这一层的话，任何没匹配上的药名都会以一个 NPE 结束 —— 而那不是被测行为。
        lenient().when(drugRepository.search(anyString(), any(Pageable.class))).thenReturn(Page.empty());
    }

    // ---------------------------------------------------------------- 成功路径

    @Test
    @DisplayName("识别成功：落 SUCCEEDED、带上模型名与耗时、药名对上字典")
    void aRecognizedPrescriptionIsPersistedAsSucceeded() throws Exception {
        givenModelReturns(GOOD_ANSWER);
        givenDrugExists("阿莫西林胶囊", 100L);

        PrescriptionOcrService.OcrResult result = service.recognize(PATIENT_ID, CONSULTATION_ID, TestImages.png());

        assertThat(result.reused()).isFalse();
        assertThat(result.view().status()).isEqualTo(OcrStatus.SUCCEEDED);
        assertThat(result.view().model()).isEqualTo(OCR_MODEL);
        assertThat(result.view().latencyMs()).isNotNegative();
        assertThat(result.view().rawText()).contains("阿莫西林胶囊");
        assertThat(result.view().drugs()).hasSize(1);
        assertThat(result.view().drugs().get(0).matchedDrugId()).isEqualTo(100L);
        assertThat(result.view().drugs().get(0).timesPerDay()).isEqualTo(3);
        assertThat(savedStatuses).containsExactly(OcrStatus.PENDING, OcrStatus.SUCCEEDED);
    }

    @Test
    @DisplayName("视图里的创建时间来自回读的那一行 —— created_at 由数据库填，不回读就恒为 null")
    void theViewCarriesTheDatabaseGeneratedTimestamp() throws Exception {
        givenModelReturns(GOOD_ANSWER);
        LocalDateTime generated = LocalDateTime.of(2026, 9, 23, 10, 30, 15, 123_000_000);
        PrescriptionOcr fromDatabase = new PrescriptionOcr();
        fromDatabase.setId(1L);
        fromDatabase.setPatientId(PATIENT_ID);
        fromDatabase.setStatus(OcrStatus.SUCCEEDED);
        fromDatabase.setCreatedAt(generated);
        when(ocrRepository.findById(anyLong())).thenReturn(Optional.of(fromDatabase));

        PrescriptionOcrService.OcrResult result = service.recognize(PATIENT_ID, CONSULTATION_ID, TestImages.png());

        // 内存里那一份的 createdAt 是 null（insertable=false），所以这个值只可能是回读来的
        assertThat(result.view().createdAt()).isEqualTo(generated);
    }

    @Test
    @DisplayName("回读不到就把内存里那份返回，不让一次已完成的识别因为展示字段失败")
    void aFailedRereadStillReturnsTheResult() throws Exception {
        givenModelReturns(GOOD_ANSWER);
        when(ocrRepository.findById(anyLong())).thenReturn(Optional.empty());

        PrescriptionOcrService.OcrResult result = service.recognize(PATIENT_ID, CONSULTATION_ID, TestImages.png());

        assertThat(result.view().status()).isEqualTo(OcrStatus.SUCCEEDED);
        assertThat(result.view().createdAt()).isNull();
    }

    @Test
    @DisplayName("PENDING 行在调模型之前就落库 —— 卡在半路的识别才数得出来")
    void thePendingRowIsWrittenBeforeTheModelIsCalled() throws Exception {
        givenModelReturns(GOOD_ANSWER);

        service.recognize(PATIENT_ID, CONSULTATION_ID, TestImages.png());

        InOrder order = inOrder(ocrRepository, llmClient);
        order.verify(ocrRepository).save(any(PrescriptionOcr.class));
        order.verify(llmClient).chatJsonWithImage(anyString(), anyString(), any(), anyString(), anyString());
        // 断言的是快照而不是 savedRows.get(0)：那是同一个实例，后面会被改成 SUCCEEDED
        assertThat(savedStatuses).startsWith(OcrStatus.PENDING);
    }

    @Test
    @DisplayName("识别记录里存的是模型的原样输出，对码结果不落库 —— 字典变了要按新字典重算")
    void theStoredPayloadIsExactlyWhatTheModelSaid() throws Exception {
        givenModelReturns(GOOD_ANSWER);
        givenDrugExists("阿莫西林胶囊", 100L);

        service.recognize(PATIENT_ID, CONSULTATION_ID, TestImages.png());

        Map<String, Object> stored = savedRows.get(1).getExtracted();
        // 存的是模型的 JSON：没有 matchedDrugId 这类我们算出来的字段混进去
        assertThat(stored).containsKeys("readable", "diagnosis", "drugs", "rawText");
        assertThat(stored.toString()).doesNotContain("matchedDrugId");
    }

    @Test
    @DisplayName("图片按内容寻址落盘，image_ref 与 sha 一起入库")
    void theImageIsStoredUnderItsOwnHash() throws Exception {
        givenModelReturns(GOOD_ANSWER);
        byte[] image = TestImages.png();

        service.recognize(PATIENT_ID, CONSULTATION_ID, image);

        PrescriptionOcr row = savedRows.get(0);
        assertThat(row.getImageSha256()).hasSize(64);
        assertThat(row.getImageRef()).isEqualTo(LocalImageStore.refOf(row.getImageSha256(), ImageFormat.PNG));
        assertThat(storageDir.resolve(row.getImageRef())).exists();
    }

    @Test
    @DisplayName("提示词里没有任何患者数据 —— 少一次出域，模型也没有可编的素材")
    void thePromptsCarryNoPatientData() throws Exception {
        Long patientId = 987654L;
        Long consultationId = 123456L;
        givenModelReturns(GOOD_ANSWER);

        service.recognize(patientId, consultationId, TestImages.png());

        ArgumentCaptor<String> system = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> user = ArgumentCaptor.forClass(String.class);
        verify(llmClient).chatJsonWithImage(system.capture(), user.capture(), any(), anyString(), anyString());

        assertThat(system.getValue() + user.getValue())
                .doesNotContain(String.valueOf(patientId))
                .doesNotContain(String.valueOf(consultationId));
    }

    // ---------------------------------------------------------------- 失败路径

    @Test
    @DisplayName("模型说这张图不是处方 → FAILED，理由留下；绝不返回「识别成功、0 味药」")
    void anUnreadableImageBecomesAFailureNotAnEmptySuccess() throws Exception {
        givenModelReturns("{\"readable\":false,\"rawText\":\"照片模糊，药名完全看不清\"}");

        assertThatThrownBy(() -> service.recognize(PATIENT_ID, CONSULTATION_ID, TestImages.png()))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("不是可识别的处方")
                .hasMessageContaining("模糊")
                .extracting(ex -> ((BizException) ex).errorCode())
                .isEqualTo(ErrorCode.OCR_FAILED);

        assertThat(savedStatuses).containsExactly(OcrStatus.PENDING, OcrStatus.FAILED);
        assertThat(savedRows.get(1).getRawText()).contains("模糊");
    }

    @Test
    @DisplayName("输出解读不了 → FAILED，且把模型的原始输出留下来（那是唯一能查的东西）")
    void anUnusableAnswerIsRecordedAsFailedWithTheRawOutput() throws Exception {
        givenModelReturns("{\"readable\":true}");

        assertThatThrownBy(() -> service.recognize(PATIENT_ID, CONSULTATION_ID, TestImages.png()))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("无法解读");

        assertThat(savedStatuses).containsExactly(OcrStatus.PENDING, OcrStatus.FAILED);
        assertThat(savedRows.get(1).getExtracted()).containsEntry("readable", true);
        assertThat(savedRows.get(1).getErrorMsg()).contains("drugs");
    }

    @Test
    @DisplayName("模型调用失败 → FAILED，成因（TIMEOUT/HTTP_ERROR/…）写进 error_msg")
    void anLlmFailureIsRecordedAsFailed() throws Exception {
        when(llmClient.chatJsonWithImage(anyString(), anyString(), any(), anyString(), anyString()))
                .thenThrow(new LlmUnavailableException(LlmUnavailableException.Reason.TIMEOUT,
                        "读取模型响应超时（8s）"));

        assertThatThrownBy(() -> service.recognize(PATIENT_ID, CONSULTATION_ID, TestImages.png()))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("TIMEOUT");

        PrescriptionOcr failed = savedRows.get(1);
        assertThat(failed.getStatus()).isEqualTo(OcrStatus.FAILED);
        assertThat(failed.getErrorMsg()).contains("TIMEOUT").contains("超时");
        assertThat(failed.getExtracted()).as("这次连模型的话都没拿到，没有原始输出可留").isNull();
    }

    @Test
    @DisplayName("模型服务被配置关掉 → 同样是失败。关掉不等于「这张方子没有药」")
    void aDisabledModelIsStillAFailure() throws Exception {
        when(llmClient.chatJsonWithImage(anyString(), anyString(), any(), anyString(), anyString()))
                .thenThrow(new LlmUnavailableException(LlmUnavailableException.Reason.DISABLED,
                        "app.llm.enabled=false"));

        assertThatThrownBy(() -> service.recognize(PATIENT_ID, CONSULTATION_ID, TestImages.png()))
                .isInstanceOf(BizException.class)
                .extracting(ex -> ((BizException) ex).errorCode())
                .isEqualTo(ErrorCode.OCR_FAILED);

        assertThat(savedStatuses).containsExactly(OcrStatus.PENDING, OcrStatus.FAILED);
    }

    @Test
    @DisplayName("不是图片 / 体积超限：连一行记录都不写，一次模型调用都不发")
    void aRejectedUploadTouchesNeitherTheDatabaseNorTheModel() {
        assertThatThrownBy(() -> service.recognize(PATIENT_ID, CONSULTATION_ID, TestImages.notAnImage()))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("只支持 PNG / JPEG / WEBP")
                .extracting(ex -> ((BizException) ex).errorCode())
                .isEqualTo(ErrorCode.BAD_REQUEST);

        assertThatThrownBy(() -> service.recognize(PATIENT_ID, CONSULTATION_ID, new byte[0]))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("为空");

        verifyNoInteractions(ocrRepository);
        verifyNoInteractions(llmClient);
    }

    @Test
    @DisplayName("超过体积上限的图在进入模型之前就被拒 —— 让模型拒一次的代价是一次付费调用")
    void anOversizedImageIsRejectedLocally() {
        byte[] image = TestImages.png();
        PrescriptionOcrService tiny = new PrescriptionOcrService(llmClient, ocrRepository, drugRepository,
                consultationRepository, new LocalImageStore(storageDir.toString()), image.length - 1, OCR_MODEL);

        assertThatThrownBy(() -> tiny.recognize(PATIENT_ID, CONSULTATION_ID, image))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("上限");

        verifyNoInteractions(llmClient);
    }

    // ---------------------------------------------------------------- 幂等

    @Test
    @DisplayName("同一患者重传同一张图：直接复用，不调模型、不写新行")
    void theSameImageFromTheSamePatientIsReused() throws Exception {
        PrescriptionOcr previous = succeededRow(1L, PATIENT_ID, GOOD_ANSWER);
        when(ocrRepository.findFirstByPatientIdAndImageSha256AndStatusOrderByIdDesc(
                anyLong(), anyString(), eq(OcrStatus.SUCCEEDED))).thenReturn(Optional.of(previous));

        PrescriptionOcrService.OcrResult result = service.recognize(PATIENT_ID, CONSULTATION_ID, TestImages.png());

        assertThat(result.reused()).isTrue();
        assertThat(result.view().id()).isEqualTo(1L);
        assertThat(result.view().drugs()).hasSize(1);
        verifyNoInteractions(llmClient);
        verify(ocrRepository, never()).save(any(PrescriptionOcr.class));
    }

    @Test
    @DisplayName("缓存按患者隔离：别的患者的同一张图不复用（那会泄露「有人传过这张图」）")
    void theCacheIsScopedToThePatient() throws Exception {
        PrescriptionOcr otherPatient = succeededRow(1L, 999L, GOOD_ANSWER);
        when(ocrRepository.findFirstByPatientIdAndImageSha256AndStatusOrderByIdDesc(
                anyLong(), anyString(), eq(OcrStatus.SUCCEEDED)))
                .thenAnswer(invocation -> invocation.getArgument(0).equals(999L)
                        ? Optional.of(otherPatient) : Optional.empty());
        givenModelReturns(GOOD_ANSWER);

        assertThat(service.recognize(999L, CONSULTATION_ID, TestImages.png()).reused()).isTrue();

        PrescriptionOcrService.OcrResult mine = service.recognize(PATIENT_ID, CONSULTATION_ID, TestImages.png());
        assertThat(mine.reused()).isFalse();
        verify(llmClient).chatJsonWithImage(anyString(), anyString(), any(), anyString(), anyString());
    }

    @Test
    @DisplayName("失败记录不会被当成缓存命中 —— 否则一张图永远重试不成功")
    void failedRecordsAreNotReused() throws Exception {
        // 仓储的查询条件本身就带 SUCCEEDED，这条断言守的是「别哪天把它去掉」
        givenModelReturns(GOOD_ANSWER);

        service.recognize(PATIENT_ID, CONSULTATION_ID, TestImages.png());

        verify(ocrRepository).findFirstByPatientIdAndImageSha256AndStatusOrderByIdDesc(
                eq(PATIENT_ID), anyString(), eq(OcrStatus.SUCCEEDED));
    }

    // ---------------------------------------------------------------- 对码

    @Test
    @DisplayName("精确同名对上一条才自动填 drugId；对上多条是「无法判定」，不是「没匹配上」")
    void matchingIsExactAndAmbiguityIsVisible() throws Exception {
        givenModelReturns("""
                {"readable":true,"drugs":[
                  {"name":"阿莫西林胶囊"},{"name":"布洛芬缓释胶囊"},{"name":"阿司匹林肠溶片"}]}
                """);
        when(drugRepository.matchExactName("阿莫西林胶囊")).thenReturn(List.of(drug(100L, "阿莫西林胶囊")));
        when(drugRepository.matchExactName("布洛芬缓释胶囊"))
                .thenReturn(List.of(drug(200L, "布洛芬缓释胶囊"), drug(201L, "布洛芬缓释胶囊")));
        when(drugRepository.matchExactName("阿司匹林肠溶片")).thenReturn(List.of());
        when(drugRepository.search(eq("阿司匹林肠溶片"), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(drug(300L, "阿司匹林肠溶片"), drug(301L, "阿司匹林维C片"))));

        List<PrescriptionOcrService.RecognizedDrug> drugs =
                service.recognize(PATIENT_ID, CONSULTATION_ID, TestImages.png()).view().drugs();

        assertThat(drugs.get(0).matchedDrugId()).isEqualTo(100L);
        assertThat(drugs.get(0).ambiguous()).isFalse();
        assertThat(drugs.get(0).candidates()).isEmpty();

        assertThat(drugs.get(1).matchedDrugId()).as("两条都同名，猜一条就是猜错一半").isNull();
        assertThat(drugs.get(1).ambiguous()).isTrue();
        assertThat(drugs.get(1).candidates()).hasSize(2);

        assertThat(drugs.get(2).matchedDrugId()).as("模糊候选是给人看的，不参与自动对码").isNull();
        assertThat(drugs.get(2).ambiguous()).isFalse();
        assertThat(drugs.get(2).candidates()).extracting(PrescriptionOcrService.DrugCandidate::name)
                .containsExactly("阿司匹林肠溶片", "阿司匹林维C片");
    }

    @Test
    @DisplayName("一条都对不上时不算错误 —— 处方照样识别成功，只是等人来选药")
    void anUnmatchedNameIsNotAFailure() throws Exception {
        givenModelReturns("{\"readable\":true,\"drugs\":[{\"name\":\"某个库里没有的药\"}]}");
        when(drugRepository.matchExactName("某个库里没有的药")).thenReturn(List.of());
        when(drugRepository.search(eq("某个库里没有的药"), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of()));

        PrescriptionOcrService.OcrResult result = service.recognize(PATIENT_ID, CONSULTATION_ID, TestImages.png());

        assertThat(result.view().status()).isEqualTo(OcrStatus.SUCCEEDED);
        assertThat(result.view().drugs().get(0).matchedDrugId()).isNull();
        assertThat(result.view().drugs().get(0).candidates()).isEmpty();
    }

    // ---------------------------------------------------------------- 读取

    @Test
    @DisplayName("读旧记录：payload 用当前规则解读不了时明说，不显示成「没有药」")
    void aPayloadThatNoLongerParsesIsReportedAsSuch() {
        PrescriptionOcr row = succeededRow(3L, PATIENT_ID, "{\"unexpected\":true}");
        when(ocrRepository.findById(3L)).thenReturn(Optional.of(row));

        PrescriptionOcrService.OcrView view = service.find(3L, patient(PATIENT_ID));

        assertThat(view.parseError()).isNotNull().contains("readable");
        assertThat(view.drugs()).isEmpty();
        assertThat(view.status()).as("状态仍按库里那条如实报").isEqualTo(OcrStatus.SUCCEEDED);
    }

    @Test
    @DisplayName("可见性：本人、该问诊的医生、药师、管理员；其余人一律「不存在」")
    void visibilityFollowsTheConsultation() {
        PrescriptionOcr row = succeededRow(4L, PATIENT_ID, GOOD_ANSWER);
        row.setConsultationId(CONSULTATION_ID);
        when(ocrRepository.findById(4L)).thenReturn(Optional.of(row));
        Consultation consultation = new Consultation();
        consultation.setPatientId(PATIENT_ID);
        consultation.setDoctorId(50L);
        when(consultationRepository.findById(CONSULTATION_ID)).thenReturn(Optional.of(consultation));

        assertThat(service.find(4L, patient(PATIENT_ID)).id()).isEqualTo(4L);
        assertThat(service.find(4L, new CurrentUser(50L, UserRole.DOCTOR)).id()).isEqualTo(4L);
        assertThat(service.find(4L, new CurrentUser(999L, UserRole.PHARMACIST)).id()).isEqualTo(4L);
        assertThat(service.find(4L, new CurrentUser(1L, UserRole.ADMIN)).id()).isEqualTo(4L);

        // 别的患者、别的医生：404 而不是 403 —— 403 等于确认了「这条记录在」
        assertThatThrownBy(() -> service.find(4L, patient(8L)))
                .isInstanceOf(BizException.class)
                .extracting(ex -> ((BizException) ex).errorCode())
                .isEqualTo(ErrorCode.NOT_FOUND);
        assertThatThrownBy(() -> service.find(4L, new CurrentUser(51L, UserRole.DOCTOR)))
                .isInstanceOf(BizException.class)
                .extracting(ex -> ((BizException) ex).errorCode())
                .isEqualTo(ErrorCode.NOT_FOUND);
    }

    @Test
    @DisplayName("没挂问诊的记录（患者自己上传的）对任何医生都不可见")
    void aRecordWithoutAConsultationIsInvisibleToDoctors() {
        PrescriptionOcr row = succeededRow(6L, PATIENT_ID, GOOD_ANSWER);
        when(ocrRepository.findById(6L)).thenReturn(Optional.of(row));

        assertThat(service.find(6L, patient(PATIENT_ID)).id()).isEqualTo(6L);
        assertThatThrownBy(() -> service.find(6L, new CurrentUser(50L, UserRole.DOCTOR)))
                .isInstanceOf(BizException.class);
        verifyNoInteractions(consultationRepository);
    }

    @Test
    @DisplayName("历史记录只能查自己的（患者）；药师与管理员不受限")
    void historyIsScopedToThePatient() {
        when(ocrRepository.findByPatientIdOrderByCreatedAtDescIdDesc(8L)).thenReturn(List.of());

        assertThatThrownBy(() -> service.historyOf(8L, patient(PATIENT_ID)))
                .isInstanceOf(BizException.class)
                .extracting(ex -> ((BizException) ex).errorCode())
                .isEqualTo(ErrorCode.NOT_FOUND);
        assertThat(service.historyOf(8L, new CurrentUser(1L, UserRole.PHARMACIST))).isEmpty();
        assertThat(service.historyOf(PATIENT_ID, patient(PATIENT_ID))).isEmpty();
    }

    // ---------------------------------------------------------------- 辅助

    private void givenModelReturns(String json) throws JsonProcessingException {
        JsonNode node = MAPPER.readTree(json);
        when(llmClient.chatJsonWithImage(anyString(), anyString(), any(), anyString(), anyString()))
                .thenReturn(node);
    }

    private void givenDrugExists(String name, Long drugId) {
        when(drugRepository.matchExactName(name)).thenReturn(List.of(drug(drugId, name)));
    }

    private static Drug drug(Long id, String name) {
        Drug drug = new Drug();
        drug.setId(id);
        drug.setName(name);
        drug.setGenericName(name);
        drug.setSpec("0.25g");
        drug.setCode("CODE" + id);
        drug.setCategory("抗感染");
        return drug;
    }

    private static PrescriptionOcr succeededRow(Long id, Long patientId, String json) {
        PrescriptionOcr row = new PrescriptionOcr();
        row.setId(id);
        row.setPatientId(patientId);
        row.setImageRef("ab/cd/" + "f".repeat(64) + ".png");
        row.setImageSha256("f".repeat(64));
        row.setStatus(OcrStatus.SUCCEEDED);
        row.setModel(OCR_MODEL);
        row.setLatencyMs(1_200);
        try {
            row.setExtracted(MAPPER.convertValue(MAPPER.readTree(json),
                    new com.fasterxml.jackson.core.type.TypeReference<LinkedHashMap<String, Object>>() {
                    }));
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException(ex);
        }
        return row;
    }

    private static CurrentUser patient(Long userId) {
        return new CurrentUser(userId, UserRole.PATIENT);
    }
}
