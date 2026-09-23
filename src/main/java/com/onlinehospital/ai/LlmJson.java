package com.onlinehospital.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * 从模型的回复里抠出一个 JSON 对象。
 *
 * <b>为什么不直接用 {@code readTree(整段回复)}。</b> 提示词里写了「只返回 JSON」，
 * 但模型经常会加一层 {@code ```json} 围栏、或者前面来一句「好的，以下是审核结果：」。
 * 那些回复在内容上完全正确，直接解析却会抛异常 —— 于是「模型答对了但我们读不出来」
 * 会与「模型答错了」变成同一个错误码，排障时无法区分。
 *
 * 做法是先剥围栏，再**按括号配平扫描**出第一个完整的对象。扫描要处理字符串里的花括号与转义
 * （模型的理由字段里写一个 {@code "{"} 就会让朴素的「找最后一个右括号」切错位置）。
 *
 * 纯函数，不调模型、不写日志：它被单测直接调用，出问题时看到的应该是断言失败而不是日志噪音。
 */
public final class LlmJson {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private LlmJson() {
    }

    /**
     * 抠出第一个配平的 JSON 对象并解析。
     *
     * @throws LlmUnavailableException {@code UNPARSEABLE} —— 没有对象、配平不了、或者不是合法 JSON。
     *         一律带上原始回复的片段：排障时要看的就是模型到底说了什么，
     *         只有一句「解析失败」等于让人去翻日志找上下文。
     */
    public static JsonNode object(String raw) {
        if (raw == null || raw.isBlank()) {
            throw unparseable("模型回复为空", raw);
        }
        String candidate = firstBalancedObject(stripFences(raw));
        if (candidate == null) {
            throw unparseable("模型回复里找不到完整的 JSON 对象", raw);
        }
        try {
            // 不用再判 isObject：候选串一定以 { 开头，而 readTree 对这种输入只会给出对象。
            // 模型回了一个数组（[{...}]）时，扫描会取出数组里那个对象 —— 这也正是我们想要的，
            // 所以「不是对象」这个分支不存在，写上去只会是一段永远走不到的代码。
            return MAPPER.readTree(candidate);
        } catch (com.fasterxml.jackson.core.JsonProcessingException ex) {
            throw unparseable("模型回复不是合法 JSON: " + ex.getOriginalMessage(), raw);
        }
    }

    /** 去掉 ``` 与 ```json 围栏。没围栏时原样返回。 */
    static String stripFences(String raw) {
        String text = raw.trim();
        if (!text.startsWith("```")) {
            return text;
        }
        int firstNewline = text.indexOf('\n');
        if (firstNewline < 0) {
            // 只有一行：```{...}``` 这种写法，去掉首尾的反引号即可
            return text.replace("`", "");
        }
        int closing = text.lastIndexOf("```");
        int end = closing > firstNewline ? closing : text.length();
        return text.substring(firstNewline + 1, end).trim();
    }

    /**
     * 扫出第一个括号配平的对象，越界或配不平返回 null。
     *
     * 用 {@code inString} 而不是逐字符找 {@code {} }：JSON 字符串里的花括号不算结构，
     * 转义引号 {@code \"} 也不算字符串结尾。这三行是这段扫描存在的全部理由。
     */
    static String firstBalancedObject(String text) {
        int start = text.indexOf('{');
        if (start < 0) {
            return null;
        }
        int depth = 0;
        boolean inString = false;
        boolean escaped = false;

        for (int i = start; i < text.length(); i++) {
            char c = text.charAt(i);
            if (inString) {
                if (escaped) {
                    escaped = false;
                } else if (c == '\\') {
                    escaped = true;
                } else if (c == '"') {
                    inString = false;
                }
                continue;
            }
            switch (c) {
                case '"' -> inString = true;
                case '{' -> depth++;
                case '}' -> {
                    depth--;
                    if (depth == 0) {
                        return text.substring(start, i + 1);
                    }
                }
                default -> {
                    // 其余字符不参与结构判定
                }
            }
        }
        return null;
    }

    /** 片段截断到 200 字符：异常消息会进日志和 dead_letter，不该被一整段回复撑爆。 */
    private static LlmUnavailableException unparseable(String message, String raw) {
        String excerpt = raw == null ? "null" : raw.strip();
        if (excerpt.length() > 200) {
            excerpt = excerpt.substring(0, 200) + "...";
        }
        return new LlmUnavailableException(LlmUnavailableException.Reason.UNPARSEABLE,
                message + "，原文片段: " + excerpt);
    }
}
