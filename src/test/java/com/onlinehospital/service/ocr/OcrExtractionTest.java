package com.onlinehospital.service.ocr;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 模型输出的解读。
 *
 * 两件事必须钉死：
 * <ol>
 *   <li><b>{@code readable=false} 与「读出来了，没有药」必须分得开。</b> 它们在数据上都是
 *       {@code drugs} 为空，但一个该让人重拍、一个在处方场景里不该存在。这条如果糊了，
 *       一个把处方看成白纸的模型会得到「识别成功，0 味药」。</li>
 *   <li><b>不确定一律往失败走。</b> 每一种「宽松解析」的方向都是把不确定读成成功，
 *       而下游会把它当医嘱用。所以 {@code readable} 只认真布尔、{@code drugs} 必须是数组、
 *       药名必须是非空字符串。</li>
 * </ol>
 */
class OcrExtractionTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    @DisplayName("能读的图：药名、规格、数值字段全部就位")
    void aReadablePrescriptionIsFullyParsed() {
        OcrExtraction extraction = parse("""
                {"readable":true,"diagnosis":"急性上呼吸道感染","rawText":"Rp: 阿莫西林胶囊 ...",
                 "drugs":[{"name":"阿莫西林胶囊","spec":"0.25g","dosage":0.5,"dosageUnit":"g",
                           "timesPerDay":3,"durationDays":7,"route":"口服","quantity":21}]}
                """);

        assertThat(extraction.readable()).isTrue();
        assertThat(extraction.diagnosis()).isEqualTo("急性上呼吸道感染");
        assertThat(extraction.rawText()).contains("阿莫西林");
        assertThat(extraction.drugs()).hasSize(1);
        OcrExtraction.Drug drug = extraction.drugs().get(0);
        assertThat(drug.name()).isEqualTo("阿莫西林胶囊");
        assertThat(drug.spec()).isEqualTo("0.25g");
        assertThat(drug.dosage()).isEqualByComparingTo(new BigDecimal("0.5"));
        assertThat(drug.dosageUnit()).isEqualTo("g");
        assertThat(drug.timesPerDay()).isEqualTo(3);
        assertThat(drug.durationDays()).isEqualTo(7);
        assertThat(drug.route()).isEqualTo("口服");
        assertThat(drug.quantity()).isEqualTo(21);
        assertThat(drug.unparsed()).isNull();
    }

    @Test
    @DisplayName("「图不可辨认」与「读出来了但没有药」是两件不同的事，必须分得开")
    void unreadableIsNotTheSameAsNoDrugs() {
        OcrExtraction unreadable = parse("{\"readable\":false,\"rawText\":\"图片模糊，无法辨认药名\"}");
        OcrExtraction emptyButReadable = parse("{\"readable\":true,\"drugs\":[]}");

        // 两者在 drugs 上完全一样 —— 正因为如此，readable 这一位是唯一能把它们分开的东西
        assertThat(unreadable.drugs()).isEmpty();
        assertThat(emptyButReadable.drugs()).isEmpty();

        assertThat(unreadable.readable()).isFalse();
        assertThat(unreadable.rawText()).as("模型说不能识别时，rawText 里的原因要留着").contains("模糊");
        assertThat(emptyButReadable.readable()).isTrue();
        assertThat(emptyButReadable.diagnosis()).isNull();
    }

    @Test
    @DisplayName("readable 只认真布尔：缺了、或者写成字符串 \"true\"，一律判定为不可用")
    void readableMustBeABoolean() {
        assertThatThrownBy(() -> parse("{\"drugs\":[]}"))
                .isInstanceOf(OcrUnusableException.class)
                .hasMessageContaining("readable");
        assertThatThrownBy(() -> parse("{\"readable\":\"true\",\"drugs\":[]}"))
                .as("这一位决定「识别成功」还是「识别失败」，在它上面容错等于把不确定读成成功")
                .isInstanceOf(OcrUnusableException.class);
    }

    @Test
    @DisplayName("说图可读却没给 drugs 数组 → 不可用，不当作「没有药」")
    void aReadableAnswerNeedsADrugsArray() {
        assertThatThrownBy(() -> parse("{\"readable\":true}"))
                .isInstanceOf(OcrUnusableException.class)
                .hasMessageContaining("drugs");
        assertThatThrownBy(() -> parse("{\"readable\":true,\"drugs\":null}"))
                .isInstanceOf(OcrUnusableException.class);
        assertThatThrownBy(() -> parse("{\"readable\":true,\"drugs\":\"没有药品\"}"))
                .isInstanceOf(OcrUnusableException.class);
    }

    @Test
    @DisplayName("不是 JSON 对象（数组、字符串、null）→ 不可用")
    void nonObjectOutputIsUnusable() {
        assertThatThrownBy(() -> parse("[]")).isInstanceOf(OcrUnusableException.class);
        assertThatThrownBy(() -> parse("\"readable\"")).isInstanceOf(OcrUnusableException.class);
    }

    @Test
    @DisplayName("读不出药名的条目进 unrecognized 保留原文，而不是被悄悄丢掉")
    void aDrugWithoutANameIsKeptAsUnrecognized() {
        OcrExtraction extraction = parse("""
                {"readable":true,"drugs":[
                  {"name":"阿莫西林胶囊","timesPerDay":3},
                  {"spec":"0.5g","timesPerDay":2},
                  {"name":"   "},
                  {"name":"布洛芬缓释胶囊"}]}
                """);

        assertThat(extraction.drugs()).extracting(OcrExtraction.Drug::name)
                .containsExactly("阿莫西林胶囊", "布洛芬缓释胶囊");
        assertThat(extraction.unrecognizedTotal()).isEqualTo(2);
        assertThat(extraction.unrecognized()).hasSize(2);
        // 原文要留着：只报「有 2 条读不出来」，医生无从判断要不要重拍
        assertThat(extraction.unrecognized().get(0)).containsEntry("spec", "0.5g");
    }

    @Test
    @DisplayName("无法识别的条目过多时，原文只留前 20 条，但真实条数照报")
    void unrecognizedIsCappedButStillCounted() {
        StringBuilder json = new StringBuilder("{\"readable\":true,\"drugs\":[");
        for (int i = 0; i < 25; i++) {
            json.append(i == 0 ? "" : ",").append("{\"spec\":\"0.5g\"}");
        }
        json.append("]}");

        OcrExtraction extraction = parse(json.toString());

        assertThat(extraction.unrecognized()).hasSize(20);
        assertThat(extraction.unrecognizedTotal())
                .as("截断的是展示，不是计数 —— 把 25 报成 20 会让人以为重拍一次就够了")
                .isEqualTo(25);
    }

    @Test
    @DisplayName("药味数超过 100 判为无效输出，而不是取前 100 条当成功")
    void tooManyDrugsIsUnusableRatherThanTruncated() {
        StringBuilder json = new StringBuilder("{\"readable\":true,\"drugs\":[");
        for (int i = 0; i < 101; i++) {
            json.append(i == 0 ? "" : ",").append("{\"name\":\"药").append(i).append("\"}");
        }
        json.append("]}");

        assertThatThrownBy(() -> parse(json.toString()))
                .isInstanceOf(OcrUnusableException.class)
                .hasMessageContaining("101");
    }

    @Test
    @DisplayName("数字字段接受 JSON 数字与数字字符串；两者结果相同")
    void numbersComeFromJsonNumbersOrNumericStrings() {
        OcrExtraction extraction = parse("""
                {"readable":true,"drugs":[{"name":"A","timesPerDay":"3","durationDays":7,"quantity":"21"}]}
                """);

        OcrExtraction.Drug drug = extraction.drugs().get(0);
        assertThat(drug.timesPerDay()).isEqualTo(3);
        assertThat(drug.durationDays()).isEqualTo(7);
        assertThat(drug.quantity()).isEqualTo(21);
        assertThat(drug.unparsed()).isNull();
    }

    @Test
    @DisplayName("小数、零、负数不四舍五入也不取绝对值：它们进 unparsed 保留原写法")
    void fractionalAndNonPositiveNumbersAreNotRounded() {
        OcrExtraction extraction = parse("""
                {"readable":true,"drugs":[{"name":"A","timesPerDay":2.5,"durationDays":0,"quantity":-3}]}
                """);

        OcrExtraction.Drug drug = extraction.drugs().get(0);
        assertThat(drug.timesPerDay()).as("2.5 次/日是模型在编，收成 2 或 3 都是我们替它做决定").isNull();
        assertThat(drug.durationDays()).isNull();
        assertThat(drug.quantity()).isNull();
        assertThat(drug.unparsed())
                .containsEntry("timesPerDay", "2.5")
                .containsEntry("durationDays", "0")
                .containsEntry("quantity", "-3");
    }

    @Test
    @DisplayName("剂量接受小数与数字字符串；「半片」这类进 unparsed")
    void dosageAcceptsDecimalsAndKeepsTheUnparseableOnes() {
        OcrExtraction extraction = parse("""
                {"readable":true,"drugs":[
                  {"name":"A","dosage":0.25},
                  {"name":"B","dosage":"0.5"},
                  {"name":"C","dosage":"半片"}]}
                """);

        assertThat(extraction.drugs().get(0).dosage()).isEqualByComparingTo(new BigDecimal("0.25"));
        assertThat(extraction.drugs().get(1).dosage()).isEqualByComparingTo(new BigDecimal("0.5"));
        assertThat(extraction.drugs().get(2).dosage()).as("转不成数就不给数，不猜一个").isNull();
        assertThat(extraction.drugs().get(2).unparsed()).containsEntry("dosage", "半片");
    }

    @Test
    @DisplayName("空白字符串当没写；首尾空白去掉")
    void blanksBecomeNullAndWhitespaceIsTrimmed() {
        OcrExtraction extraction = parse("""
                {"readable":true,"drugs":[{"name":" 阿莫西林胶囊 ","spec":"   ","route":null}]}
                """);

        OcrExtraction.Drug drug = extraction.drugs().get(0);
        assertThat(drug.name()).isEqualTo("阿莫西林胶囊");
        assertThat(drug.spec()).as("空串与 null 在下游是两种不同的显示，统一成 null").isNull();
        assertThat(drug.route()).isNull();
    }

    @Test
    @DisplayName("超长字段被截断，rawText 按 MySQL TEXT 的字节上限留了余量")
    void longFieldsAreTruncated() {
        String longName = "药".repeat(500);
        String longRaw = "字".repeat(10_000);

        OcrExtraction extraction = parse(
                "{\"readable\":true,\"rawText\":\"" + longRaw + "\",\"drugs\":[{\"name\":\"" + longName + "\"}]}");

        assertThat(extraction.drugs().get(0).name()).hasSize(200);
        assertThat(extraction.rawText()).hasSize(8_000);
        // TEXT 是 65535 **字节**，中文一字最多 4 字节 —— 8000 字约 32KB，留了一倍余量。
        // 这条断言守的是「改大这个数之前先算一遍字节数」。
        assertThat(extraction.rawText().length() * 4).isLessThan(65_535);
    }

    @Test
    @DisplayName("多出来的键忽略掉：模型偶尔多给一个 confidence 不该让整次识别失败")
    void unknownKeysAreIgnored() {
        OcrExtraction extraction = parse("""
                {"readable":true,"confidence":0.93,"note":"这是一张门诊处方",
                 "drugs":[{"name":"A","frequency":"每日三次","refilled":false}]}
                """);

        assertThat(extraction.drugs()).hasSize(1);
        assertThat(extraction.drugs().get(0).name()).isEqualTo("A");
    }

    private static OcrExtraction parse(String json) {
        try {
            JsonNode node = MAPPER.readTree(json);
            return OcrExtraction.parse(node);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("测试用例里的 JSON 不合法: " + json, ex);
        }
    }
}
