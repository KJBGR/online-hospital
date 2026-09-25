package com.onlinehospital.service.review;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.onlinehospital.ai.LlmClient;
import com.onlinehospital.ai.LlmUnavailableException;
import com.onlinehospital.domain.entity.Drug;
import com.onlinehospital.domain.entity.Prescription;
import com.onlinehospital.domain.entity.PrescriptionItem;
import com.onlinehospital.domain.enums.ReviewDimension;
import com.onlinehospital.domain.enums.ReviewVerdict;
import com.onlinehospital.repository.DrugInteractionRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataAccessResourceFailureException;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 语义审方维度。**这一维是唯一一个「外部服务挂了」会经过的路径**，所以断言的重点
 * 不是「模型说了什么」，而是「模型没说的时候我们怎么办」：
 *
 * <ul>
 *   <li>模型不可用 → 先跑一次本地保守兜底：查到多跳严重路径就是 BLOCK，
 *       查不到就是 ERROR（处方留待审转人工）。**两种都不是 PASS。**</li>
 *   <li>模型答了读不懂的话 → ERROR，**不是 BLOCK**（驳回要医生改方重提，代价不对称）。</li>
 *   <li>模型答「ERROR」「SKIPPED」 → 不认。那是我们自己的执行状态，让它写出来汇总层会读错。</li>
 *   <li>配置关掉 → SKIPPED，**不是 ERROR**，否则每张处方都停在待审。</li>
 * </ul>
 *
 * 这些边界在 mock 下测就够了 —— 它们全是判据，与网络无关。
 * 「真发出去长什么样」由 {@code LlmClientTest} 用真本地服务覆盖，两边不重复。
 */
@ExtendWith(MockitoExtension.class)
class SemanticReviewerTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Mock
    private LlmClient llmClient;

    @Mock
    private DrugInteractionRepository interactionRepository;

    // ---------------------------------------------------------------- 失败契约

    @Test
    @DisplayName("模型总开关关着 → SKIPPED，且一次调用都不发")
    void disabledMeansSkippedWithoutCalling() {
        when(llmClient.enabled()).thenReturn(false);

        ReviewDimensionResult result = new SemanticReviewer(llmClient).review(context());

        assertThat(result.verdict()).isEqualTo(ReviewVerdict.SKIPPED);
        assertThat(result.dimension()).isEqualTo(ReviewDimension.SEMANTIC);
        // 关着的时候连提示词都不该拼 —— 拼了就会在日志里留一行「调用失败」，
        // 把真正的故障淹掉。
        verify(llmClient, never()).chatJson(anyString(), anyString());
        assertThat(String.valueOf(result.detail().get(0).get("skipped"))).contains("enabled=false");
    }

    @Test
    @DisplayName("模型超时 → ERROR，不是 PASS")
    void timeoutIsErrorNotPass() {
        when(llmClient.enabled()).thenReturn(true);
        when(llmClient.chatJson(anyString(), anyString()))
                .thenThrow(new LlmUnavailableException(LlmUnavailableException.Reason.TIMEOUT, "读超时 8000ms"));

        ReviewDimensionResult result = new SemanticReviewer(llmClient).review(context());

        assertThat(result.verdict()).isEqualTo(ReviewVerdict.ERROR);
        assertThat(result.verdict()).isNotEqualTo(ReviewVerdict.PASS);
        assertThat(String.valueOf(result.detail().get(0).get("error")))
                .contains("TIMEOUT").contains("读超时 8000ms");
    }

    @Test
    @DisplayName("HTTP 5xx / 401 / 响应体读不出来 → 一律 ERROR")
    void everyOtherFailureReasonIsError() {
        for (LlmUnavailableException.Reason reason : List.of(
                LlmUnavailableException.Reason.HTTP_ERROR,
                LlmUnavailableException.Reason.UNREACHABLE,
                LlmUnavailableException.Reason.MALFORMED_RESPONSE,
                LlmUnavailableException.Reason.UNPARSEABLE,
                LlmUnavailableException.Reason.NO_API_KEY)) {

            LlmClient client = org.mockito.Mockito.mock(LlmClient.class);
            when(client.enabled()).thenReturn(true);
            when(client.chatJson(anyString(), anyString()))
                    .thenThrow(new LlmUnavailableException(reason, "boom"));

            ReviewDimensionResult result = new SemanticReviewer(client).review(context());

            assertThat(result.verdict())
                    .as("reason=%s 必须是 ERROR", reason)
                    .isEqualTo(ReviewVerdict.ERROR);
        }
    }

    @Test
    @DisplayName("客户端自己说「关着的」→ SKIPPED，不让一个被关掉的开关变成一次 ERROR")
    void disabledFromTheClientIsSkipped() {
        when(llmClient.enabled()).thenReturn(true);
        when(llmClient.chatJson(anyString(), anyString()))
                .thenThrow(new LlmUnavailableException(LlmUnavailableException.Reason.DISABLED, "enabled=false"));

        ReviewDimensionResult result = new SemanticReviewer(llmClient).review(context());

        assertThat(result.verdict()).isEqualTo(ReviewVerdict.SKIPPED);
    }

    // ---------------------------------------------------------------- 结论解析

    @Test
    @DisplayName("PASS/WARN/BLOCK 三态，分数由我们算（不采信模型自报）")
    void verdictsMapToOurOwnScores() {
        assertThat(reviewOf("{\"verdict\":\"PASS\",\"reason\":\"合理\"}").verdict())
                .isEqualTo(ReviewVerdict.PASS);
        assertThat(reviewOf("{\"verdict\":\"WARN\",\"reason\":\"留意\"}").verdict())
                .isEqualTo(ReviewVerdict.WARN);
        assertThat(reviewOf("{\"verdict\":\"BLOCK\",\"reason\":\"禁忌\"}").verdict())
                .isEqualTo(ReviewVerdict.BLOCK);

        assertThat(reviewOf("{\"verdict\":\"PASS\"}").score()).isZero();
        assertThat(reviewOf("{\"verdict\":\"WARN\"}").score()).isEqualTo(40);
        // 模型同时报了个分也不采纳：它给的分没校准过，而 score 要进复核排序
        assertThat(reviewOf("{\"verdict\":\"BLOCK\",\"score\":1}").score()).isEqualTo(100);
    }

    @Test
    @DisplayName("取值大小写与空白都容忍")
    void verdictIsTrimmedAndCaseInsensitive() {
        assertThat(reviewOf("{\"verdict\":\"  warn \"}").verdict()).isEqualTo(ReviewVerdict.WARN);
    }

    @Test
    @DisplayName("模型答了读不懂的话 → ERROR，不是 BLOCK")
    void unparseableVerdictIsErrorNotBlock() {
        // 按 BLOCK 记会把一次格式抖动变成一次自动驳回，而驳回要医生改方重提。
        // 与 IndicationReviewer 的「读不出来就阻断」刻意相反 —— 那边读的是我们自己的禁忌表。
        ReviewDimensionResult result = reviewOf("{\"verdict\":\"MAYBE\",\"reason\":\"说不准\"}");

        assertThat(result.verdict()).isEqualTo(ReviewVerdict.ERROR);
        assertThat(String.valueOf(result.detail().get(0).get("error")))
                .contains("MAYBE").contains("PASS/WARN/BLOCK");
    }

    @Test
    @DisplayName("模型答 ERROR / SKIPPED → 不认（那是我们自己的执行状态）")
    void ourOwnExecutionStatesAreNotModelConclusions() {
        // valueOf 会把这两个解析成功，于是汇总层读到 ERROR 会以为「这一维根本没审」，
        // 读到 SKIPPED 会以为「按设计没跑」—— 而实际是模型刚给了一个结论。
        assertThat(reviewOf("{\"verdict\":\"ERROR\"}").verdict()).isEqualTo(ReviewVerdict.ERROR);
        assertThat(reviewOf("{\"verdict\":\"SKIPPED\"}").verdict()).isEqualTo(ReviewVerdict.ERROR);
        assertThat(reviewOf("{\"verdict\":\"error\"}").verdict()).isEqualTo(ReviewVerdict.ERROR);
    }

    @Test
    @DisplayName("verdict 缺失或为空 → ERROR")
    void missingVerdictIsError() {
        assertThat(reviewOf("{\"reason\":\"忘了给结论\"}").verdict()).isEqualTo(ReviewVerdict.ERROR);
        assertThat(reviewOf("{\"verdict\":\"\"}").verdict()).isEqualTo(ReviewVerdict.ERROR);
    }

    // ---------------------------------------------------------------- 明细留存

    @Test
    @DisplayName("明细留着模型的原话 —— 否则一行 SEMANTIC=BLOCK 无法复核")
    void detailKeepsWhatTheModelActuallySaid() {
        when(llmClient.enabled()).thenReturn(true);
        when(llmClient.model()).thenReturn("qwen-plus");
        when(llmClient.chatJson(anyString(), anyString()))
                .thenReturn(node("{\"verdict\":\"WARN\",\"reason\":\"老年患者建议减量\"}"));

        ReviewDimensionResult result = new SemanticReviewer(llmClient).review(context());

        assertThat(result.detail()).hasSize(1);
        Map<String, Object> detail = result.detail().get(0);
        assertThat(detail.get("verdict")).isEqualTo("WARN");
        assertThat(detail.get("reason")).isEqualTo("老年患者建议减量");
        assertThat(detail.get("model")).isEqualTo("qwen-plus");
        assertThat(String.valueOf(detail.get("raw"))).contains("老年患者建议减量");
    }

    @Test
    @DisplayName("超长 reason / raw 被截断，明细不会撑爆 detail 列")
    void longFieldsAreTruncated() {
        String longReason = "理由".repeat(400);
        ReviewDimensionResult result = reviewOf("{\"verdict\":\"PASS\",\"reason\":\"" + longReason + "\"}");

        Map<String, Object> detail = result.detail().get(0);
        assertThat(String.valueOf(detail.get("reason"))).hasSizeLessThanOrEqualTo(303);
        assertThat(String.valueOf(detail.get("raw"))).hasSizeLessThanOrEqualTo(803);
    }

    @Test
    @DisplayName("有延迟记录（哪怕为 0，字段也得在）")
    void latencyIsRecorded() {
        assertThat(reviewOf("{\"verdict\":\"PASS\"}").latencyMs()).isGreaterThanOrEqualTo(0);
    }

    // ---------------------------------------------------------------- 提示词

    @Test
    @DisplayName("提示词把库里的事实全带上：药名、规格、剂量、次数、天数、途径、总量、日上限、已登记禁忌")
    void promptCarriesEveryFactWeHave() {
        Drug drug = new Drug();
        drug.setId(1L);
        drug.setName("华法林");
        drug.setSpec("2.5mg");
        drug.setMaxDailyDose(new BigDecimal("5.000"));
        drug.setDoseUnit("mg");
        drug.setContraindications(List.of(Map.of("keyword", "胃溃疡", "verdict", "BLOCK", "note", "出血风险")));

        PrescriptionItem item = new PrescriptionItem();
        item.setDrugId(1L);
        item.setDosage(new BigDecimal("2.500"));
        item.setDosageUnit("mg");
        item.setTimesPerDay(3);
        item.setDurationDays(7);
        item.setRoute("口服");
        item.setQuantity(21);

        String prompt = capturedUserPrompt(new ReviewContext(new Prescription(), List.of(item),
                Map.of(1L, drug), "房颤"));

        assertThat(prompt)
                .contains("【主诉】房颤")
                .contains("华法林")
                .contains("2.5mg")
                .contains("单次 2.500mg")
                .contains("每日 3 次")
                .contains("共 7 天")
                .contains("途径 口服")
                .contains("开药总量 21")
                // 日上限是我们库里的登记值，不是让模型去回忆标准剂量 ——
                // 后者是它最容易记错、而我们最容易被一段流畅错话骗过去的地方
                .contains("该药登记日上限 5.000mg")
                .contains("已登记禁忌：胃溃疡(BLOCK) 出血风险");
    }

    @Test
    @DisplayName("药品查不到 / 字段为空时不炸，缺的写成占位并继续")
    void missingFactsBecomePlaceholders() {
        PrescriptionItem item = new PrescriptionItem();
        item.setDrugId(999L);
        item.setTimesPerDay(2);

        String prompt = capturedUserPrompt(new ReviewContext(new Prescription(), List.of(item),
                Map.of(), "头痛"));

        assertThat(prompt).contains("#999").contains("单次 未知").contains("未提供");
    }

    @Test
    @DisplayName("主诉为空也照发 —— 「不知道主诉」本身是模型该看到的输入")
    void blankChiefComplaintStillAsksTheModel() {
        String prompt = capturedUserPrompt(new ReviewContext(new Prescription(), List.of(),
                Map.of(), null));

        assertThat(prompt).startsWith("【主诉】未提供");
    }

    @Test
    @DisplayName("系统提示词与常量完全一致，且带上了三条约定的约束")
    void systemPromptIsTheDeclaredOne() {
        ArgumentCaptor<String> system = ArgumentCaptor.forClass(String.class);
        reviewOf("{\"verdict\":\"PASS\"}");

        verify(llmClient).chatJson(system.capture(), anyString());
        assertThat(system.getValue()).isEqualTo(SemanticReviewer.SYSTEM_PROMPT);
        assertThat(system.getValue())
                .contains("不要引入处方里没有提到的疾病")
                .contains("信息不足或把握不大时给 WARN");
    }

    // ---------------------------------------------------------------- 收敛式降级

    @Test
    @DisplayName("模型挂了但图里有一条多跳 MAJOR 路径 → BLOCK，明细里写清是兜底判的、原始失败原因也留着")
    void theFallbackBlocksOnASevereMultiHopPath() {
        modelFailsWith(LlmUnavailableException.Reason.TIMEOUT, "读超时 8000ms");
        // 深度 2、两端都在处方内：这正是「中间体不在处方里」的那种传导路径的形状
        when(interactionRepository.findReachableWithin(anyCollection(), anyInt()))
                .thenReturn(List.of(path(1L, 2L, "MAJOR", 2)));

        ReviewDimensionResult result = fallbackReviewer().review(twoDrugContext());

        assertThat(result.verdict()).isEqualTo(ReviewVerdict.BLOCK);
        assertThat(result.dimension()).isEqualTo(ReviewDimension.SEMANTIC);
        assertThat(result.score()).as("BLOCK 的分数由我们自己的表定").isEqualTo(100);

        Map<String, Object> note = result.detail().get(0);
        assertThat(String.valueOf(note.get("fallback"))).contains("兜底");
        assertThat(String.valueOf(note.get("failureReason"))).isEqualTo("TIMEOUT");
        assertThat(String.valueOf(note.get("failureMessage"))).contains("读超时 8000ms");

        // 明细要能让药师复核「凭什么这么判」—— 一行 SEMANTIC=BLOCK 本身既不能确认也不能反驳
        assertThat(result.detail()).hasSize(2);
        Map<String, Object> hit = result.detail().get(1);
        assertThat(hit.get("depth")).isEqualTo(2);
        assertThat(hit.get("direct")).isEqualTo(false);
        assertThat(hit.get("severity")).isEqualTo("MAJOR");
        assertThat(hit.get("fromDrugName")).as("药名要去 context 里查回来，明细里不能只有 id").isEqualTo("阿司匹林");
        assertThat(hit.get("toDrugName")).isEqualTo("华法林");
        assertThat(String.valueOf(hit.get("fallback"))).as("这一条本身就要写明它没经过模型复核").contains("未经模型复核");
    }

    @Test
    @DisplayName("兜底只会给出 BLOCK 或 ERROR —— 「不确定」一律落到转人工，绝不落成 PASS/WARN")
    void theFallbackNeverRelaxes() {
        modelFailsWith(LlmUnavailableException.Reason.HTTP_ERROR, "503");

        record Case(String why, DrugInteractionRepository.InteractionPath path,
                    ReviewVerdict expected) {
        }
        List<Case> cases = List.of(
                new Case("一条路径都没有", null, ReviewVerdict.ERROR),
                new Case("深度 1（那就是直接边，本该由相互作用维判定）", path(1L, 2L, "MAJOR", 1),
                        ReviewVerdict.ERROR),
                new Case("深度为 null（读不出来就不猜）", path(1L, 2L, "MAJOR", null), ReviewVerdict.ERROR),
                new Case("MODERATE 只有 WARN，而 WARN 是放松", path(1L, 3L, "MODERATE", 2),
                        ReviewVerdict.ERROR),
                new Case("MINOR", path(1L, 3L, "MINOR", 2), ReviewVerdict.ERROR),
                new Case("严重度是个我们不认识的值", path(1L, 3L, "SEVERE_ISH", 2), ReviewVerdict.ERROR),
                new Case("严重度为 null", path(1L, 3L, "null", 2), ReviewVerdict.ERROR),
                new Case("多跳 CONTRAINDICATED", path(1L, 3L, "CONTRAINDICATED", 2),
                        ReviewVerdict.BLOCK));

        for (Case sample : cases) {
            when(interactionRepository.findReachableWithin(anyCollection(), anyInt()))
                    .thenReturn(sample.path() == null ? List.of() : List.of(sample.path()));

            ReviewVerdict verdict = fallbackReviewer().review(twoDrugContext()).verdict();

            assertThat(verdict).as("兜底在「%s」时必须给出 %s", sample.why(), sample.expected())
                    .isEqualTo(sample.expected());
            assertThat(verdict)
                    .as("兜底在「%s」时给出了 %s —— 相对 ERROR 这是放松，等于上游一挂就放行风险处方",
                            sample.why(), verdict)
                    .isNotIn(ReviewVerdict.PASS, ReviewVerdict.WARN);
        }
    }

    @Test
    @DisplayName("一参构造器（没有图可查）：兜底无处可查 → ERROR，且错误消息说明兜底也查过了")
    void withoutAGraphTheFallbackStillLandsOnError() {
        modelFailsWith(LlmUnavailableException.Reason.UNREACHABLE, "连不上");

        ReviewDimensionResult result = new SemanticReviewer(llmClient).review(twoDrugContext());

        assertThat(result.verdict()).isEqualTo(ReviewVerdict.ERROR);
        assertThat(String.valueOf(result.detail().get(0).get("error")))
                .contains("UNREACHABLE").contains("连不上").contains("转人工");
    }

    @Test
    @DisplayName("查图的 SQL 也挂了（模型与库同时不可用）→ 吞掉异常、如实报 ERROR，而不是把栈抛出去")
    void aBrokenGraphQueryStillLandsOnError() {
        modelFailsWith(LlmUnavailableException.Reason.TIMEOUT, "读超时");
        when(interactionRepository.findReachableWithin(anyCollection(), anyInt()))
                .thenThrow(new DataAccessResourceFailureException("connection refused"));

        ReviewDimensionResult result = fallbackReviewer().review(twoDrugContext());

        assertThat(result.verdict()).isEqualTo(ReviewVerdict.ERROR);
        assertThat(String.valueOf(result.detail().get(0).get("error"))).contains("TIMEOUT");
    }

    @Test
    @DisplayName("单药处方不去查图 —— 一条边都不可能有，那次查询只是白跑")
    void aSingleDrugPrescriptionDoesNotQueryTheGraph() {
        modelFailsWith(LlmUnavailableException.Reason.TIMEOUT, "读超时");

        ReviewDimensionResult result = new SemanticReviewer(llmClient, interactionRepository, 2)
                .review(context());

        assertThat(result.verdict()).isEqualTo(ReviewVerdict.ERROR);
        verifyNoInteractions(interactionRepository);
    }

    @Test
    @DisplayName("模型正常时一次都不查图 —— 兜底不是「每次都跑一遍」的第二条判定路径")
    void theGraphIsOnlyTouchedWhenTheModelIsUnavailable() {
        when(llmClient.enabled()).thenReturn(true);
        when(llmClient.chatJson(anyString(), anyString())).thenReturn(node("{\"verdict\":\"PASS\"}"));

        ReviewDimensionResult result = fallbackReviewer().review(twoDrugContext());

        assertThat(result.verdict()).isEqualTo(ReviewVerdict.PASS);
        verifyNoInteractions(interactionRepository);
    }

    // ---------------------------------------------------------------- 辅助

    private SemanticReviewer fallbackReviewer() {
        return new SemanticReviewer(llmClient, interactionRepository, 2);
    }

    private void modelFailsWith(LlmUnavailableException.Reason reason, String message) {
        when(llmClient.enabled()).thenReturn(true);
        when(llmClient.chatJson(anyString(), anyString()))
                .thenThrow(new LlmUnavailableException(reason, message));
    }

    /** 两药处方 —— 兜底的前提是「处方内至少两种药」，单药连查的必要都没有。 */
    private static ReviewContext twoDrugContext() {
        Drug aspirin = drug(1L, "阿司匹林");
        Drug warfarin = drug(2L, "华法林");
        List<PrescriptionItem> items = List.of(item(1L), item(2L));
        return new ReviewContext(new Prescription(), items,
                Map.of(1L, aspirin, 2L, warfarin), "房颤");
    }

    private static PrescriptionItem item(Long drugId) {
        PrescriptionItem item = new PrescriptionItem();
        item.setDrugId(drugId);
        item.setDosage(new BigDecimal("1.000"));
        item.setTimesPerDay(1);
        return item;
    }

    private static Drug drug(Long id, String name) {
        Drug drug = new Drug();
        drug.setId(id);
        drug.setName(name);
        return drug;
    }

    /** 多跳路径的桩。严重度传字符串，正是原生查询回来的形状。 */
    private static DrugInteractionRepository.InteractionPath path(Long from, Long to,
                                                                String severity, Integer depth) {
        return new DrugInteractionRepository.InteractionPath() {
            @Override
            public Long getFromDrugId() {
                return from;
            }

            @Override
            public Long getToDrugId() {
                return to;
            }

            @Override
            public String getSeverity() {
                return severity;
            }

            @Override
            public String getMechanism() {
                return "CYP3A4";
            }

            @Override
            public String getDescription() {
                return "经代谢环节传导";
            }

            @Override
            public Boolean getRequiresAction() {
                return false;
            }

            @Override
            public Integer getDepth() {
                return depth;
            }
        };
    }

    private ReviewDimensionResult reviewOf(String json) {
        when(llmClient.enabled()).thenReturn(true);
        when(llmClient.chatJson(anyString(), anyString())).thenReturn(node(json));
        return new SemanticReviewer(llmClient).review(context());
    }

    private String capturedUserPrompt(ReviewContext context) {
        when(llmClient.enabled()).thenReturn(true);
        when(llmClient.chatJson(anyString(), anyString())).thenReturn(node("{\"verdict\":\"PASS\"}"));

        new SemanticReviewer(llmClient).review(context);

        ArgumentCaptor<String> user = ArgumentCaptor.forClass(String.class);
        verify(llmClient).chatJson(anyString(), user.capture());
        return user.getValue();
    }

    private static ReviewContext context() {
        return new ReviewContext(new Prescription(), List.of(), Map.of(), "头痛");
    }

    private static JsonNode node(String json) {
        try {
            return MAPPER.readTree(json);
        } catch (Exception ex) {
            throw new IllegalStateException("测试夹具 JSON 写错了: " + json, ex);
        }
    }
}
