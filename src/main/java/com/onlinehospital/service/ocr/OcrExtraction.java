package com.onlinehospital.service.ocr;

import com.fasterxml.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 一次处方识别的**模型输出解读结果**。纯函数：{@code JsonNode} 进，结构出，不碰数据库也不碰网络。
 *
 * <b>第一位的 {@code readable} 是这个类存在的理由。</b> 「这张图不是处方／糊到认不出来」与
 * 「这是一张处方，上面没有药」在数据上是同一个形状（{@code drugs} 为空），
 * 但处置完全相反：前者的正确动作是让人重拍，后者在处方场景里根本不该发生。
 * 用一个布尔把它们分开，再把「不可辨认」一路走成失败 —— 这是本模块的 fail-closed 底线。
 * 没有这一位，一个把处方看成白纸的模型会得到「识别成功，0 味药」。
 *
 * <b>解析是严格的，宁可失败也不猜。</b> {@code readable} 必须是真布尔（不认字符串 "true"）、
 * {@code drugs} 必须是数组、药名必须是非空字符串。宽松解析在这里的每一个「容错」，
 * 方向都是把不确定读成「识别成功」—— 而下游会把它当医嘱用。
 *
 * <b>认不出来但确实存在的字段不丢，进 {@code unparsed}。</b> 比如模型给了
 * {@code "timesPerDay": "每日三次"}，我们转不成整数。丢掉它，医生看到的就是一张
 * 「这些字段本来就是空的」的处方；留着它，医生看到的是「模型说了每日三次，但格式没对上」。
 * 前者是数据丢失，后者是一次可处理的不确定。
 */
public record OcrExtraction(boolean readable,
                            String diagnosis,
                            List<Drug> drugs,
                            List<Map<String, Object>> unrecognized,
                            int unrecognizedTotal,
                            String rawText) {

    /**
     * 单条药品。
     *
     * 全部字段都可空 —— 图上没写就是没写，不要替它补一个「常规剂量」。
     * 补出来的数字和医生写的数字在库里长得一模一样，事后没人分得清哪个是抄来的。
     */
    public record Drug(String name,
                       String spec,
                       BigDecimal dosage,
                       String dosageUnit,
                       Integer timesPerDay,
                       Integer durationDays,
                       String route,
                       Integer quantity,
                       Map<String, Object> unparsed) {
    }

    private static final int NAME_MAX = 200;
    private static final int TEXT_MAX = 200;
    private static final int SHORT_MAX = 50;

    /**
     * 转写全文的上限。**不是随手定的 20000**：列类型是 MySQL 的 TEXT，
     * 上限 65535 **字节**；中文在 utf8mb4 下一字最多 4 字节，8000 字约 32KB，
     * 留了一倍余量。写 20000 字的话在真库上会以「Data too long」失败 ——
     * 而那是一条识别成功的记录，本该入库的。
     */
    static final int RAW_TEXT_MAX = 8_000;

    /** 一张处方上的药味数上限。超了说明模型在胡写，不是这张方子特别长。 */
    private static final int MAX_DRUGS = 100;

    /** 无法识别的条目最多留这么多条原文，`unrecognizedTotal` 记真实条数。 */
    private static final int UNRECOGNIZED_KEPT = 20;

    /**
     * 解读模型的输出。结构不可用就抛 {@link OcrUnusableException}。
     *
     * {@code readable == false} **不是**异常：那是一个明确的、合法的结论
     * （图不是处方／糊到认不出来），要走「识别失败」那条路落库并如实告诉调用方。
     */
    public static OcrExtraction parse(JsonNode node) {
        if (node == null || !node.isObject()) {
            throw new OcrUnusableException("模型输出不是 JSON 对象: " + excerpt(node));
        }
        JsonNode readable = node.path("readable");
        if (!readable.isBoolean()) {
            // 不认 "true"/"yes"/1。这一位决定「识别成功」还是「识别失败」，
            // 在它上面做容错，等于把「模型没答这一位」读成「识别成功」。
            throw new OcrUnusableException("模型输出缺少布尔字段 readable（实际: " + excerpt(readable) + "）");
        }

        String rawText = cap(node.path("rawText").isTextual() ? node.path("rawText").asText().strip() : null,
                RAW_TEXT_MAX);
        if (!readable.asBoolean()) {
            return new OcrExtraction(false, null, List.of(), List.of(), 0, rawText);
        }

        JsonNode drugs = node.path("drugs");
        if (!drugs.isArray()) {
            throw new OcrUnusableException("模型说图可读，但没有给出 drugs 数组（实际: " + excerpt(drugs) + "）");
        }
        if (drugs.size() > MAX_DRUGS) {
            // 不截断取前 N 条：那会让一次明显的模型故障表现为一次「识别成功，100 味药」。
            throw new OcrUnusableException("模型给出了 " + drugs.size() + " 条药品，超过 "
                    + MAX_DRUGS + " 条上限，判定为无效输出");
        }

        List<Drug> parsed = new ArrayList<>(drugs.size());
        List<Map<String, Object>> unrecognized = new ArrayList<>();
        int unrecognizedTotal = 0;
        for (JsonNode entry : drugs) {
            String name = text(entry.path("name"), NAME_MAX);
            if (name == null) {
                unrecognizedTotal++;
                if (unrecognized.size() < UNRECOGNIZED_KEPT) {
                    unrecognized.add(asRawMap(entry));
                }
                continue;
            }
            parsed.add(new Drug(name,
                    text(entry.path("spec"), TEXT_MAX),
                    decimal(entry.path("dosage")),
                    text(entry.path("dosageUnit"), SHORT_MAX),
                    timesPerDay(entry.path("timesPerDay")),
                    durationDays(entry.path("durationDays")),
                    text(entry.path("route"), SHORT_MAX),
                    quantity(entry.path("quantity")),
                    unparsedOf(entry)));
        }
        return new OcrExtraction(true, text(node.path("diagnosis"), TEXT_MAX), parsed,
                unrecognized, unrecognizedTotal, rawText);
    }

    /**
     * 记录了「模型给了值但我们转不成数」的字段，原样保留它的写法。
     *
     * 只在真的发生了转换失败时才建这个 map —— 空 map 会让每一条正常记录都多一个
     * 什么也没说的键，而读的人会开始怀疑那些键是不是有别的意思。
     */
    private static Map<String, Object> unparsedOf(JsonNode entry) {
        Map<String, Object> unparsed = new LinkedHashMap<>();
        collectIfUnparsed(entry, "dosage", unparsed);
        collectIfUnparsed(entry, "timesPerDay", unparsed);
        collectIfUnparsed(entry, "durationDays", unparsed);
        collectIfUnparsed(entry, "quantity", unparsed);
        return unparsed.isEmpty() ? null : unparsed;
    }

    private static void collectIfUnparsed(JsonNode entry, String field, Map<String, Object> into) {
        JsonNode value = entry.path(field);
        if (value.isMissingNode() || value.isNull()) {
            return;
        }
        boolean parseable = switch (field) {
            case "dosage" -> decimal(value) != null;
            default -> positiveInt(value) != null;
        };
        if (!parseable) {
            into.put(field, cap(value.isValueNode() ? value.asText() : value.toString(), TEXT_MAX));
        }
    }

    /** 单次剂量。接受 JSON 数字，也接受 "0.5" 这种数字字符串 —— 后者是模型的常见写法且无歧义。 */
    private static BigDecimal decimal(JsonNode node) {
        if (node.isNumber()) {
            return node.decimalValue();
        }
        String text = text(node, SHORT_MAX);
        if (text == null) {
            return null;
        }
        try {
            BigDecimal value = new BigDecimal(text);
            return value.signum() > 0 ? value : null;
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static Integer timesPerDay(JsonNode node) {
        return positiveInt(node);
    }

    private static Integer durationDays(JsonNode node) {
        return positiveInt(node);
    }

    private static Integer quantity(JsonNode node) {
        return positiveInt(node);
    }

    /**
     * 正整数。小数一律当解析失败（不是四舍五入）：{@code "timesPerDay": 2.5} 是模型在编，
     * 把它收成 2 或 3 都是我们替它做了决定，而这两个决定在临床上不一样。
     */
    private static Integer positiveInt(JsonNode node) {
        if (node.isIntegralNumber()) {
            long value = node.asLong();
            return value > 0 && value <= Integer.MAX_VALUE ? (int) value : null;
        }
        String text = text(node, SHORT_MAX);
        if (text == null) {
            return null;
        }
        try {
            int value = Integer.parseInt(text);
            return value > 0 ? value : null;
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static String text(JsonNode node, int max) {
        if (node == null || !node.isTextual()) {
            return null;
        }
        String value = node.asText().strip();
        return value.isEmpty() ? null : cap(value, max);
    }

    private static String cap(String value, int max) {
        if (value == null) {
            return null;
        }
        return value.length() <= max ? value : value.substring(0, max);
    }

    private static Map<String, Object> asRawMap(JsonNode entry) {
        Map<String, Object> raw = new LinkedHashMap<>();
        entry.fields().forEachRemaining(field ->
                raw.put(field.getKey(), cap(field.getValue().isValueNode()
                        ? field.getValue().asText() : field.getValue().toString(), TEXT_MAX)));
        return raw;
    }

    private static String excerpt(JsonNode node) {
        if (node == null || node.isMissingNode()) {
            return "（缺失）";
        }
        String text = node.toString().replaceAll("\\s+", " ");
        return cap(text, TEXT_MAX) + (text.length() > TEXT_MAX ? "..." : "");
    }
}
