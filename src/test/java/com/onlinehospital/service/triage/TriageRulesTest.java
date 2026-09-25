package com.onlinehospital.service.triage;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 规则表的判定语义。**不启动 Spring** —— {@link TriageRules} 是纯数据 + 纯函数，
 * 它能被这样测就是这个设计想要的结果。
 *
 * <p>这里钉的不是「哪些词命中」（那是 {@code triage-rules.yaml} 的内容，会一直变），
 * 而是**判定规则本身**：怎么算命中、并列怎么办、什么配置该在启动期就炸。
 * 前者是数据、改了就改测试；后者是语义、改了就是改行为。
 */
class TriageRulesTest {

    /** 一份最小的规则表。刻意不抄真实的 yaml —— 抄了之后改 yaml 就要改这里。 */
    private static TriageRules rules() {
        return new TriageRules(List.of(
                new TriageRules.Rule("CARDIO", List.of("胸闷", "心悸")),
                new TriageRules.Rule("RESP", List.of("咳嗽", "胸闷")),
                new TriageRules.Rule("GASTRO", List.of("胃痛"))),
                24, 7);
    }

    // ---------- 归一化 ----------

    @Test
    @DisplayName("归一化只留字母与数字：空白、标点、符号全丢，并统一小写")
    void normalizationKeepsOnlyLettersAndDigits() {
        assertThat(TriageRules.normalize("胸 闷、心悸！")).isEqualTo("胸闷心悸");
        assertThat(TriageRules.normalize("ABC-def_123")).isEqualTo("abcdef123");
        assertThat(TriageRules.normalize("   ")).isEmpty();
        assertThat(TriageRules.normalize(null)).isEmpty();
    }

    @Test
    @DisplayName("匹配是归一化之后做的：写「胸 闷」和写「胸闷」是同一件事")
    void matchingHappensOnNormalizedText() {
        // 患者不会按规则表的写法打字。归一化就是为这件事存在的
        assertThat(rules().match("胸 闷，两天了").departmentCode()).isEqualTo("CARDIO");
        assertThat(rules().match("胸闷！").departmentCode()).isEqualTo("CARDIO");
    }

    // ---------- 命中与并列 ----------

    @Test
    @DisplayName("命中词数多者胜：两个词压过一个词，哪怕那个词属于更靠前的科室")
    void theRuleWithMoreHitsWins() {
        // 「胸闷」同时属于 CARDIO 与 RESP。只写胸闷时 CARDIO 赢（靠前），
        // 加上「咳嗽」之后 RESP 有两个命中，结论必须被掰过去
        assertThat(rules().match("胸闷").departmentCode()).isEqualTo("CARDIO");
        assertThat(rules().match("胸闷咳嗽").departmentCode()).isEqualTo("RESP");
        assertThat(rules().match("胸闷咳嗽").matchedKeywords())
                .as("R 3.1：命中词要摆出来，结论才可复核")
                .containsExactlyInAnyOrder("胸闷", "咳嗽");
    }

    @Test
    @DisplayName("并列时文件里靠上的胜 —— 所以顺序是判定的一部分，不是排版")
    void tiesGoToTheRuleListedFirst() {
        // 换过来写，同一个输入就该给出另一个结论
        TriageRules reversed = new TriageRules(List.of(
                new TriageRules.Rule("RESP", List.of("胸闷")),
                new TriageRules.Rule("CARDIO", List.of("胸闷"))), 24, 7);

        assertThat(rules().match("胸闷").departmentCode()).isEqualTo("CARDIO");
        assertThat(reversed.match("胸闷").departmentCode()).isEqualTo("RESP");
    }

    @Test
    @DisplayName("没命中与空输入都返回 null —— 调用方据此走模型兜底，而不是拿到一个瞎猜的科室")
    void noHitAndBlankInputReturnNull() {
        assertThat(rules().match("脚趾甲有点长")).isNull();
        assertThat(rules().match("")).isNull();
        assertThat(rules().match("   ")).isNull();
        assertThat(rules().match(null)).isNull();
    }

    @Test
    @DisplayName("规则关键词里的标点在构造期就被归一化掉了")
    void keywordsAreNormalizedAtConstruction() {
        TriageRules withPunctuation = new TriageRules(
                List.of(new TriageRules.Rule("CARDIO", List.of("心 悸", "胸闷!"))), 24, 7);

        assertThat(withPunctuation.match("心悸").departmentCode()).isEqualTo("CARDIO");
        assertThat(withPunctuation.match("胸闷").departmentCode()).isEqualTo("CARDIO");
    }

    // ---------- 构造期校验 ----------

    @Test
    @DisplayName("TTL 或窗口 < 1 在启动期就炸 —— TTL=0 的表现是缓存永远不命中，而模型的账照付")
    void aNonPositiveTtlOrWindowIsRejected() {
        List<TriageRules.Rule> one = List.of(new TriageRules.Rule("CARDIO", List.of("胸闷")));

        assertThatThrownBy(() -> new TriageRules(one, 0, 7))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("cache-ttl-hours");
        assertThatThrownBy(() -> new TriageRules(one, 24, 0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("doctor-window-days");
    }

    @Test
    @DisplayName("空关键词的规则在启动期就炸 —— 它永远不会命中，但在 yaml 里看着和别的规则一样")
    void aRuleWithoutKeywordsIsRejected() {
        assertThatThrownBy(() -> new TriageRules(
                List.of(new TriageRules.Rule("CARDIO", List.of())), 24, 7))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("永远不会命中");

        // 词有，但归一化之后什么都不剩（全是标点）—— 和上面是同一种病
        assertThatThrownBy(() -> new TriageRules(
                List.of(new TriageRules.Rule("CARDIO", List.of("、。！"))), 24, 7))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("归一化之后全为空");
    }

    @Test
    @DisplayName("没写 department 的规则在启动期就炸")
    void aRuleWithoutADepartmentIsRejected() {
        assertThatThrownBy(() -> new TriageRules(
                List.of(new TriageRules.Rule("  ", List.of("胸闷"))), 24, 7))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("没写 department");
    }

    @Test
    @DisplayName("空规则表在启动期就炸 —— 那不是「宽松配置」，是「功能整个不存在」")
    void anEmptyRuleTableIsRejected() {
        assertThatThrownBy(() -> new TriageRules(List.of(), 24, 7))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("app.triage.rules 为空");
        assertThatThrownBy(() -> new TriageRules(null, 24, 7))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("app.triage.rules 为空");
    }

    // ---------- 其余只读访问 ----------

    @Test
    @DisplayName("departmentCodes 去重且保持文件顺序 —— 启动期拿它校验科室真的存在")
    void departmentCodesAreDistinctAndInFileOrder() {
        TriageRules duplicated = new TriageRules(List.of(
                new TriageRules.Rule("CARDIO", List.of("胸闷")),
                new TriageRules.Rule("resp", List.of("咳嗽")),
                new TriageRules.Rule("CARDIO", List.of("心悸"))), 12, 3);

        assertThat(duplicated.departmentCodes())
                .as("小写的 code 也要归一化成大写，否则启动期校验会漏掉它")
                .containsExactly("CARDIO", "RESP");
        assertThat(duplicated.cacheTtl()).isEqualTo(java.time.Duration.ofHours(12));
        assertThat(duplicated.doctorWindowDays()).isEqualTo(3);
    }
}
