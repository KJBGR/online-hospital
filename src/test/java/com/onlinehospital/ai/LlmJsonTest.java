package com.onlinehospital.ai;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 从模型回复里抠 JSON。
 *
 * 这一层的价值全在「模型答对了但我们读不出来」这一侧 —— 那些回复在内容上完全正确，
 * 只有格式上带了围栏或前后缀。所以下面每个用例都同时断言两件事：
 * 内容读对了，**而且**读错的情况确实抛异常（而不是返回一个空对象让上层当成「没风险」）。
 */
class LlmJsonTest {

    @Test
    @DisplayName("裸对象直接读")
    void plainObject() {
        JsonNode node = LlmJson.object("{\"verdict\":\"PASS\",\"reason\":\"无相互作用\"}");

        assertThat(node.path("verdict").asText()).isEqualTo("PASS");
        assertThat(node.path("reason").asText()).isEqualTo("无相互作用");
    }

    @Test
    @DisplayName("```json 围栏：模型最常见的写法，剥掉后内容一字不能少")
    void fencedWithLanguageTag() {
        String raw = """
                ```json
                {"verdict":"BLOCK","reason":"与华法林联用出血风险高"}
                ```
                """;

        assertThat(LlmJson.object(raw).path("verdict").asText()).isEqualTo("BLOCK");
    }

    @Test
    @DisplayName("无语言标记的 ``` 围栏同样处理")
    void fencedWithoutLanguageTag() {
        assertThat(LlmJson.object("```\n{\"a\":1}\n```").path("a").asInt()).isEqualTo(1);
    }

    @Test
    @DisplayName("前后带散文：抠出中间那个对象，而不是把整段当 JSON 解析")
    void surroundedByProse() {
        String raw = "好的，以下是审核结果：\n{\"verdict\":\"WARN\",\"reason\":\"剂量偏高\"}\n希望有帮助。";

        assertThat(LlmJson.object(raw).path("reason").asText()).isEqualTo("剂量偏高");
    }

    @Test
    @DisplayName("字符串里的花括号不算结构 —— 理由字段里写 \"{\" 会让朴素实现切错位置")
    void bracesInsideStringsDoNotCount() {
        JsonNode node = LlmJson.object("{\"reason\":\"格式是 {\\\"a\\\": 1} 这样\"}");

        assertThat(node.path("reason").asText()).isEqualTo("格式是 {\"a\": 1} 这样");
    }

    @Test
    @DisplayName("转义引号不结束字符串 —— 否则后面的花括号会被当成结构括号")
    void escapedQuoteDoesNotEndTheString() {
        JsonNode node = LlmJson.object("{\"reason\":\"他说 \\\"没问题}\\\" 就走了\"}");

        assertThat(node.path("reason").asText()).isEqualTo("他说 \"没问题}\" 就走了");
    }

    @Test
    @DisplayName("嵌套对象：取的是最外层那个，不是遇到的第一个右括号")
    void nestedObjects() {
        JsonNode node = LlmJson.object("{\"outer\":{\"inner\":{\"deep\":7}}}");

        assertThat(node.path("outer").path("inner").path("deep").asInt()).isEqualTo(7);
    }

    @Test
    @DisplayName("前面还有一个配平的对象时，取第一个（提示词要求只回一个，多回的不猜）")
    void takesTheFirstBalancedObject() {
        JsonNode node = LlmJson.object("{\"first\":1} 另外 {\"second\":2}");

        assertThat(node.has("first")).isTrue();
        assertThat(node.has("second")).isFalse();
    }

    @Test
    @DisplayName("括号配不平 → 抛异常，绝不返回半个对象")
    void unbalancedThrows() {
        assertThatThrownBy(() -> LlmJson.object("{\"verdict\":\"PASS\""))
                .isInstanceOf(LlmUnavailableException.class)
                .hasMessageContaining("找不到完整的 JSON 对象");
    }

    @Test
    @DisplayName("压根没有对象 → 抛异常（返回空对象等于放行，这是最坏的一类失败）")
    void noObjectAtAllThrows() {
        assertThatThrownBy(() -> LlmJson.object("我需要更多信息才能判断。"))
                .isInstanceOf(LlmUnavailableException.class)
                .hasMessageContaining("找不到完整的 JSON 对象");
    }

    @Test
    @DisplayName("空回复 → 抛异常，不返回 null")
    void blankThrows() {
        assertThatThrownBy(() -> LlmJson.object("   "))
                .isInstanceOf(LlmUnavailableException.class)
                .hasMessageContaining("回复为空");
    }

    @Test
    @DisplayName("配平了但不是合法 JSON → 抛异常，且带上原文片段（排障要看的就是模型说了什么）")
    void invalidJsonMentionsTheOriginalText() {
        assertThatThrownBy(() -> LlmJson.object("{\"verdict\": PASS,}"))
                .isInstanceOf(LlmUnavailableException.class)
                .hasMessageContaining("不是合法 JSON")
                .hasMessageContaining("verdict");
    }

    @Test
    @DisplayName("模型把对象包在数组里 → 取出数组里那个对象（扫描本来就跳过前导的 [ ）")
    void arrayWrappedObjectIsStillExtracted() {
        assertThat(LlmJson.object("[{\"verdict\":\"PASS\"}]").path("verdict").asText()).isEqualTo("PASS");
    }

    @Test
    @DisplayName("原文片段截断到 200 字符：异常消息会进日志和死信表，不该被整段回复撑爆")
    void excerptIsTruncated() {
        String huge = "这段不是 JSON，只是很长的散文。".repeat(60);

        assertThatThrownBy(() -> LlmJson.object(huge))
                .isInstanceOf(LlmUnavailableException.class)
                .hasMessageEndingWith("...")
                .satisfies(thrown -> assertThat(thrown.getMessage().length())
                        .as("近千字符的原文只能留 200 出头")
                        .isLessThan(400));
    }
}
