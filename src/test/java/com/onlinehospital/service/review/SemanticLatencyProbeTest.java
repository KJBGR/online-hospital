package com.onlinehospital.service.review;

import com.onlinehospital.ai.LlmClient;
import com.onlinehospital.domain.entity.Drug;
import com.onlinehospital.domain.entity.Prescription;
import com.onlinehospital.domain.entity.PrescriptionItem;
import com.onlinehospital.domain.enums.ReviewVerdict;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 真实模型的延迟探针。**这不是回归测试，是标尺。**
 *
 * <b>默认不跑。</b> 需要显式设 {@code LLM_PROBE=1} 且环境里有 key。两条理由：
 * 它会真的花 token；而「跑一次真实调用」这件事不该发生在 {@code mvn test} 里 ——
 * CI 上没有 key，装了 key 的机器上则会每次构建都打一次外部服务。
 *
 * <b>它存在的理由：{@code app.llm.timeout-ms} 与 {@code app.review.semantic-timeout-ms}
 * 这两个默认值必须是量出来的。</b> 定小了，语义维度恒定超时、每张处方转人工，
 * 而表现是「模型太慢」；定大了，一次模型抖动会把开方请求的事务连接按住不放
 * （{@code PrescriptionService.issue()} 全程一个事务，那个类的注释里写了代价）。
 * 猜出来的数字两边都够不着。
 *
 * <b>唯一的断言是「都拿到了结论」。</b> 不断言具体毫秒 —— 那取决于当天网络，
 * 写死了就是一个会随机红的测试。延迟数字打到 stdout，用 grep 取。
 *
 * 用法（key 只经 .env，绝不进命令行）：
 * <pre>
 *   set -a; . ./.env; set +a
 *   LLM_PROBE=1 mvn -o test -Dtest=SemanticLatencyProbeTest
 * </pre>
 */
@EnabledIf("probeRequested")
class SemanticLatencyProbeTest {

    /** 少于这个数 P90 没有意义；多于这个数花的 token 换不来更多信息。 */
    private static final int ROUNDS = 10;

    /** 与 application.yml 的默认值对齐 —— 改了那边要一起改，否则量出来的余量是假的。 */
    private static final int LLM_TIMEOUT_MS = 8_000;
    private static final int SEMANTIC_TIMEOUT_MS = 10_000;

    @Test
    @DisplayName("真实调用 10 次：打印延迟分布，断言每次都拿到了可用的结论")
    void measuresRealLatency() {
        LlmClient client = new LlmClient(true, require("DASHSCOPE_API_KEY"),
                env("DASHSCOPE_BASE_URL", "https://dashscope.aliyuncs.com/compatible-mode/v1"),
                env("LLM_MODEL", "qwen-plus"), LLM_TIMEOUT_MS, 0);
        SemanticReviewer reviewer = new SemanticReviewer(client);
        ReviewContext context = realisticContext();

        // 提示词长度直接决定延迟，所以连同它一起报 —— 下次换个更长的处方再量，才有一致的对照。
        System.out.printf("[probe] model=%s timeout=%dms semanticBudget=%dms rounds=%d promptChars=%d%n",
                client.model(), LLM_TIMEOUT_MS, SEMANTIC_TIMEOUT_MS, ROUNDS,
                SemanticReviewer.userPrompt(context).length());

        List<ReviewDimensionResult> results = new ArrayList<>(ROUNDS);
        for (int i = 0; i < ROUNDS; i++) {
            ReviewDimensionResult result = reviewer.review(context);
            results.add(result);
            System.out.printf("[probe] #%02d verdict=%s latency=%dms %s%n",
                    i + 1, result.verdict(), result.latencyMs(), excerpt(result));
        }

        printSummary(results);

        // 这不是「性能达标」，而是「在默认预算下真实模型能稳定给出可解析的结论」。
        // 红了意味着：要么预算定小了，要么提示词让模型不肯按格式回答 —— 两种都得人来看。
        assertThat(results).allSatisfy(result -> assertThat(result.verdict())
                .as("模型没在 %dms 内给出可解析的结论，明细: %s", LLM_TIMEOUT_MS, result.detail())
                .isIn(ReviewVerdict.PASS, ReviewVerdict.WARN, ReviewVerdict.BLOCK));
    }

    private static void printSummary(List<ReviewDimensionResult> results) {
        long[] sorted = results.stream().mapToLong(ReviewDimensionResult::latencyMs).sorted().toArray();
        Map<ReviewVerdict, Long> byVerdict = results.stream()
                .collect(Collectors.groupingBy(ReviewDimensionResult::verdict,
                        () -> new EnumMap<>(ReviewVerdict.class), Collectors.counting()));

        System.out.printf("[probe-summary] n=%d min=%dms p50=%dms p90=%dms max=%dms verdicts=%s%n",
                sorted.length, sorted[0], percentile(sorted, 0.50), percentile(sorted, 0.90),
                sorted[sorted.length - 1], byVerdict);
        // 撞满预算的那几次必须单独报 —— 混在 max 里看不出「有一次直接等满了 8 秒」。
        System.out.printf("[probe-summary] nearTimeout(>=%dms)=%d  余量(超时-p90)=%dms  语义段预算余量=%dms%n",
                LLM_TIMEOUT_MS, results.stream().filter(r -> r.latencyMs() >= LLM_TIMEOUT_MS).count(),
                LLM_TIMEOUT_MS - percentile(sorted, 0.90),
                SEMANTIC_TIMEOUT_MS - sorted[sorted.length - 1]);
    }

    /** 最近秩法。样本只有 10 个，插值给的小数位是假精度。 */
    private static long percentile(long[] sorted, double q) {
        int index = (int) Math.ceil(q * sorted.length) - 1;
        return sorted[Math.max(0, Math.min(index, sorted.length - 1))];
    }

    private static String excerpt(ReviewDimensionResult result) {
        Map<String, Object> detail = result.detail().get(0);
        Object text = detail.containsKey("reason") ? detail.get("reason") : detail.get("error");
        return "detail=" + text;
    }

    /**
     * 一张贴近真实形态的处方：三种药、有主诉、有禁忌与日上限。
     * 探针不能拿空处方去量 —— 提示词长度是延迟的一阶因素。
     */
    private static ReviewContext realisticContext() {
        Map<Long, Drug> drugs = Map.of(
                1L, drug(1L, "阿司匹林肠溶片", "100mg", "300.000", "mg",
                        List.of(Map.of("keyword", "胃溃疡", "verdict", "BLOCK", "note", "出血风险增加"),
                                Map.of("keyword", "哮喘", "verdict", "WARN", "note", "阿司匹林哮喘"))),
                2L, drug(2L, "华法林钠片", "2.5mg", "10.000", "mg",
                        List.of(Map.of("keyword", "妊娠", "verdict", "BLOCK", "note", "致畸"))),
                3L, drug(3L, "克拉霉素片", "0.25g", "1.000", "g", List.of()));

        List<PrescriptionItem> items = List.of(
                item(1L, "100.000", "mg", 1, 14, 14),
                item(2L, "2.500", "mg", 1, 14, 14),
                item(3L, "0.250", "g", 2, 7, 14));

        return new ReviewContext(new Prescription(), items, drugs,
                "患者男，68 岁，房颤病史，近日胸闷心悸，既往胃溃疡病史，长期服用阿司匹林");
    }

    private static PrescriptionItem item(Long drugId, String dosage, String unit,
                                         int timesPerDay, int days, int quantity) {
        PrescriptionItem item = new PrescriptionItem();
        item.setDrugId(drugId);
        item.setDosage(new BigDecimal(dosage));
        item.setDosageUnit(unit);
        item.setFrequency(timesPerDay >= 3 ? "TID" : timesPerDay == 2 ? "BID" : "QD");
        item.setTimesPerDay(timesPerDay);
        item.setDurationDays(days);
        item.setRoute("口服");
        item.setQuantity(quantity);
        return item;
    }

    private static Drug drug(Long id, String name, String spec, String maxDailyDose, String doseUnit,
                             List<Map<String, Object>> contraindications) {
        Drug drug = new Drug();
        drug.setId(id);
        drug.setName(name);
        drug.setSpec(spec);
        drug.setMaxDailyDose(new BigDecimal(maxDailyDose));
        drug.setDoseUnit(doseUnit);
        drug.setContraindications(contraindications);
        return drug;
    }

    @SuppressWarnings("unused")
    static boolean probeRequested() {
        return "1".equals(System.getenv("LLM_PROBE")) && !read("DASHSCOPE_API_KEY").isBlank();
    }

    private static String require(String key) {
        String value = read(key);
        if (value.isBlank()) {
            throw new IllegalStateException("环境变量 " + key + " 为空。探针需要真实 key："
                    + "用 `set -a; . ./.env; set +a` 载入，不要把它写进命令行");
        }
        return value;
    }

    private static String env(String key, String fallback) {
        String value = read(key);
        return value.isBlank() ? fallback : value;
    }

    private static String read(String key) {
        String value = System.getenv(key);
        return value == null ? "" : value.trim();
    }
}
