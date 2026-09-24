package com.onlinehospital.service.ocr;

import com.fasterxml.jackson.databind.JsonNode;
import com.onlinehospital.ai.LlmClient;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 真实视觉模型的探针。**这不是回归测试，是标尺 —— 而且是本模块唯一能证明
 * 「模型真的看见了这张图」的东西。**
 *
 * <b>默认不跑。</b> 需要显式设 {@code LLM_PROBE=1} 且环境里有 key。理由与
 * {@code SemanticLatencyProbeTest} 相同：它真的花 token，而「跑一次真实调用」
 * 不该发生在 {@code mvn test} 里 —— CI 上没有 key，装了 key 的机器上则会每次构建都打一次外部服务。
 *
 * <b>它回答三个猜不出来的问题：</b>
 * <ol>
 *   <li>{@link PrescriptionOcrService#SYSTEM_PROMPT} 里那六条约束（照抄、不补全、
 *       数字得是数字）真实模型到底守不守 —— 提示词写了不等于模型听了。</li>
 *   <li>{@code app.ocr.model} 填的是不是一个视觉模型。<b>填成纯文本模型不会报错</b>：
 *       图片分片被忽略，模型照着我们提示词里那个 JSON 形状**编一张处方**出来，
 *       字段齐全、格式合法、看着完全合理。这是本模块唯一不能靠失败发现的配置错误，
 *       而这张图上的字是本地画上去的，所以「它说出了那串字」就等于「它真的看到了」。</li>
 *   <li>一次带图的调用要多久。这直接决定 {@code app.llm.timeout-ms}（默认 8s，连接与读取共用）
 *       够不够 —— 那个数原本是按「300 字文本问答」估的，而图片让请求体大了一到两个数量级
 *       （base64 再涨三分之一），带图调用的耗时**从未量过**。</li>
 * </ol>
 *
 * <b>断言只用画上去的那串字。</b> 图是本地的 {@link PrescriptionImage} 画的，内容已知，
 * 所以每一句断言都能追溯到「图上第几行」。拿一张真处方照片来测反而断言不了 ——
 * 那张图上有什么，我们并不知道，模型说对了说错了都看不出来。
 *
 * 用法（key 只经 .env，绝不进命令行）：
 * <pre>
 *   set -a; . ./.env; set +a
 *   LLM_PROBE=1 mvn -o test -Dtest=OcrModelProbeTest
 * </pre>
 */
@EnabledIf("probeRequested")
class OcrModelProbeTest {

    /** 视觉调用比文本调用贵且慢，3 次够看出「是否稳定」，再多花的 token 换不来新信息。 */
    private static final int ROUNDS = 3;

    /**
     * 与 application.yml 的 {@code app.llm.timeout-ms} **同一份契约**：那边写的是
     * {@code ${LLM_TIMEOUT_MS:8000}}，所以这里也读同一个环境变量、同一个默认值 ——
     * 量出来的余量才对得上「线上真的会用多少秒」。
     *
     * <p>写成硬编码 8000 会让这个探针**永远不可能通过**：2026-09-24 在硅基流动上实测
     * {@code Qwen/Qwen3-VL-32B-Instruct} 三次带图调用是 5081 / 17862 / 48992ms，
     * 全部超 8s。要量真实耗时就设 {@code LLM_TIMEOUT_MS=60000} 再跑，别改这个字面量。
     */
    private static final int LLM_TIMEOUT_MS = intEnv("LLM_TIMEOUT_MS", 8_000);

    /**
     * 画在图上的那张处方。
     *
     * 编号是一串**不可能被翻译**的字符：药名可能被模型译成中文（那也说明它读懂了，
     * 断言里两种写法都接受），而编号只可能来自图上，所以它是「真看见了」的硬证据。
     */
    private static final String SERIAL = "RX-7731-QZ";
    private static final String FIRST_DRUG = "Amoxicillin";
    private static final String SECOND_DRUG = "Ibuprofen";

    private static final String[] ON_THE_IMAGE = {
            "PRESCRIPTION   NO. " + SERIAL,
            "Patient: ZHANG WEI        M 68",
            "1. Amoxicillin Capsules 0.25g     0.5g  TID  x 7d",
            "2. Ibuprofen Tablets 0.3g         0.3g  BID  x 3d",
            "Diagnosis: acute upper respiratory infection",
    };

    @Test
    @DisplayName("真图 + 真提示词：打印延迟与解析结果，断言模型读出了图上那几行")
    void readsWhatIsActuallyOnTheImage() {
        String model = env("OCR_MODEL", "qwen-vl-plus");
        LlmClient client = new LlmClient(true, require("DASHSCOPE_API_KEY"),
                env("DASHSCOPE_BASE_URL", "https://dashscope.aliyuncs.com/compatible-mode/v1"),
                model, LLM_TIMEOUT_MS, 0);
        byte[] image = PrescriptionImage.withText(ON_THE_IMAGE);

        System.out.printf("[probe] model=%s timeout=%dms rounds=%d imageBytes=%d base64Chars=%d%n",
                model, LLM_TIMEOUT_MS, ROUNDS, image.length, image.length * 4 / 3);

        List<Long> latencies = new ArrayList<>(ROUNDS);
        for (int round = 1; round <= ROUNDS; round++) {
            long startedAt = System.currentTimeMillis();
            JsonNode answer = client.chatJsonWithImage(PrescriptionOcrService.SYSTEM_PROMPT,
                    PrescriptionOcrService.USER_PROMPT, image, ImageFormat.PNG.mediaType(), model);
            long latencyMs = System.currentTimeMillis() - startedAt;
            latencies.add(latencyMs);

            OcrExtraction extraction = OcrExtraction.parse(answer);
            System.out.printf("[probe] #%d latency=%dms readable=%s drugs=%d rawText=%s%n",
                    round, latencyMs, extraction.readable(), extraction.drugs().size(),
                    excerpt(extraction.rawText()));
            System.out.printf("[probe] #%d names=%s%n", round,
                    extraction.drugs().stream().map(OcrExtraction.Drug::name).toList());

            verifyWhatIsOnTheImage(extraction, round);
        }

        printSummary(latencies);
    }

    /**
     * 逐条对着图上的字验。
     *
     * 每一条的失败消息里都带上模型实际说了什么 —— 探针红了的时候，
     * 要判断的是「提示词要改」还是「模型不认这张图」，而不是再跑一次。
     */
    private static void verifyWhatIsOnTheImage(OcrExtraction extraction, int round) {
        assertThat(extraction.readable())
                .as("#%d 模型说这张图不可辨认。rawText=%s", round, extraction.rawText())
                .isTrue();

        assertThat(normalized(extraction.rawText()))
                .as("#%d 图上第 1 行写着 %s，模型没读出来。rawText=%s", round, SERIAL, extraction.rawText())
                .contains(normalized(SERIAL));

        List<String> names = extraction.drugs().stream().map(OcrExtraction.Drug::name).toList();
        assertSomeNameMatches(names, FIRST_DRUG, "阿莫西林", round, "3");
        assertSomeNameMatches(names, SECOND_DRUG, "布洛芬", round, "4");
    }

    /**
     * 药名两种写法都算数：要求「照原样抄」的提示词很可能被译成中文，而那同样说明模型读懂了那一行 ——
     * 假的失败会让人去改一个本来没问题的提示词。真正排除「它在编」的是编号那条断言。
     */
    private static void assertSomeNameMatches(List<String> names, String latin, String chinese,
                                              int round, String line) {
        boolean found = names.stream().map(OcrModelProbeTest::normalized)
                .anyMatch(name -> name.contains(latin.toUpperCase(Locale.ROOT)) || name.contains(chinese));

        assertThat(found)
                .as("#%d 图上第 %s 行写的是一味 %s（译成「%s」也算读到了）。模型实际读到的是 %s",
                        round, line, latin, chinese, names)
                .isTrue();
    }

    private static void printSummary(List<Long> latencies) {
        long[] sorted = latencies.stream().mapToLong(Long::longValue).sorted().toArray();
        System.out.printf("[probe-summary] n=%d min=%dms p50=%dms max=%dms%n",
                sorted.length, sorted[0], sorted[sorted.length / 2], sorted[sorted.length - 1]);
        // 撞满超时的那几次必须单独报：混在 max 里看不出「有一次直接等满了 8 秒」——
        // 那是「8s 这个默认值对带图调用不够用」的信号，而它的表现是识别恒定失败。
        System.out.printf("[probe-summary] nearTimeout(>=%dms)=%d  余量(超时-max)=%dms%n",
                LLM_TIMEOUT_MS, latencies.stream().filter(ms -> ms >= LLM_TIMEOUT_MS).count(),
                LLM_TIMEOUT_MS - sorted[sorted.length - 1]);
    }

    /** 只留字母数字与汉字：模型抄编号时的破折号、空格、大小写都不该让断言红。 */
    private static String normalized(String value) {
        return value == null ? "" : value.toUpperCase(Locale.ROOT).replaceAll("[^0-9A-Z\\u4e00-\\u9fa5]", "");
    }

    private static String excerpt(String value) {
        if (value == null) {
            return "(null)";
        }
        String flat = value.replaceAll("\\s+", " ");
        return flat.length() <= 120 ? flat : flat.substring(0, 120) + "…";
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

    /** 与 application.yml 的 {@code ${LLM_TIMEOUT_MS:8000}} 同一套解析：空值回落默认，非数字直接报错。 */
    private static int intEnv(String key, int fallback) {
        String value = read(key);
        if (value.isBlank()) {
            return fallback;
        }
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException ex) {
            throw new IllegalStateException("环境变量 " + key + " 不是整数：" + value, ex);
        }
    }

    private static String read(String key) {
        String value = System.getenv(key);
        return value == null ? "" : value.trim();
    }
}
