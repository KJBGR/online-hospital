package com.onlinehospital.service.triage;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 分诊规则表：症状关键词 → 科室。内容在 {@code classpath:triage-rules.yaml}。
 *
 * <p><b>「命中词数多者胜；并列时文件里靠上的胜」是这里唯一的判定语义。</b>
 * 用计数而不是「第一个命中就返回」，是因为同一个症状经常同时属于两个科
 * （「胸闷」在心内科和呼吸内科都有），而计数能用「咳嗽胸闷」里的咳嗽把结论掰回呼吸内科 ——
 * 这正是希望发生的事。持平才落到顺序，所以顺序是判定的一部分，改顺序等于改结果。
 *
 * <p>纯数据 + 纯函数：没有 IO、不持有仓库、不调模型。规则表的正确性因此可以在
 * 不启动 Spring 的单测里直接问 —— {@code TriageRulesTest} 就是这么做的。
 *
 * <p>构造期把关键词归一化一遍缓存起来。规则是启动时读一次的静态配置，
 * 每次请求重新归一化几十个词纯属白烧 CPU，而这段代码跑在每一次分诊上。
 */
@ConfigurationProperties(prefix = "app.triage")
public class TriageRules {

    /** 一条规则：科室 code + 关键词。YAML 里的书写顺序就是优先级。 */
    public record Rule(String department, List<String> keywords) {
    }

    /** 归一化后的规则。只在本类内部用。 */
    private record Compiled(String department, List<String> keywords) {
    }

    /**
     * 命中结果。
     *
     * <p>带上**是哪几个词命中的**，不是为了让日志好看：一行「推荐心内科」是既无法反驳
     * 也无法确认的，而它是患者挂号时唯一的依据。把命中的词摆出来，这条结论才可复核。
     */
    public record Match(String departmentCode, List<String> matchedKeywords) {
    }

    private final List<Compiled> compiled;
    private final Duration cacheTtl;
    private final int doctorWindowDays;

    public TriageRules(List<Rule> rules,
                       @DefaultValue("24") int cacheTtlHours,
                       @DefaultValue("7") int doctorWindowDays) {
        if (cacheTtlHours < 1) {
            throw new IllegalArgumentException("app.triage.cache-ttl-hours 必须 >= 1，实际为 " + cacheTtlHours
                    + " —— 0 的表现是每次请求都当作未命中，缓存等于不存在，而模型的账照付");
        }
        if (doctorWindowDays < 1) {
            throw new IllegalArgumentException("app.triage.doctor-window-days 必须 >= 1，实际为 " + doctorWindowDays);
        }

        List<Compiled> prepared = new ArrayList<>();
        if (rules != null) {
            for (Rule rule : rules) {
                if (rule == null || rule.department() == null || rule.department().isBlank()) {
                    throw new IllegalArgumentException("app.triage.rules 里有一条没写 department");
                }
                String department = rule.department().trim().toUpperCase(Locale.ROOT);
                // 这两条都在启动期炸，不留到运行期：一份空关键词的规则永远不会命中，
                // 但它在 YAML 里看着和别的规则一模一样 —— 正是「看着在用、其实没用」那类东西。
                if (rule.keywords() == null || rule.keywords().isEmpty()) {
                    throw new IllegalArgumentException("科室 " + department
                            + " 没有任何关键词：这条规则永远不会命中，要么补词，要么删掉它");
                }
                List<String> keywords = rule.keywords().stream()
                        .map(TriageRules::normalize)
                        .filter(keyword -> !keyword.isEmpty())
                        .toList();
                if (keywords.isEmpty()) {
                    throw new IllegalArgumentException("科室 " + department
                            + " 的关键词归一化之后全为空（只剩标点或空白？）");
                }
                prepared.add(new Compiled(department, keywords));
            }
        }
        if (prepared.isEmpty()) {
            // 空规则表不是「宽松配置」，是「功能整个不存在」：模型默认关着，
            // 于是分诊对任何症状都只会答「没匹配到」—— 而接口照样返回 200。
            throw new IllegalArgumentException(
                    "app.triage.rules 为空：分诊会退化成「只靠模型」，而 app.llm.enabled 默认是 false");
        }

        this.compiled = List.copyOf(prepared);
        this.cacheTtl = Duration.ofHours(cacheTtlHours);
        this.doctorWindowDays = doctorWindowDays;
    }

    /**
     * 归一化：只留下字母与数字，其余（空白、标点、符号）一律丢弃，并统一小写。
     *
     * <p><b>匹配与缓存键共用这一个函数，这是刻意的。</b>两边各写一套的后果不是「不好看」——
     * 是「胸闷、心悸」在匹配时等价于「胸闷心悸」、在缓存键里却不等价，
     * 于是缓存命中率莫名其妙地低，而没有任何一处会报错。
     */
    public static String normalize(String text) {
        if (text == null) {
            return "";
        }
        StringBuilder out = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (Character.isLetterOrDigit(c)) {
                out.append(Character.toLowerCase(c));
            }
        }
        return out.toString();
    }

    /** 命中最多关键词的那条规则；并列时取文件里靠上的。没命中返回 {@code null}。 */
    public Match match(String symptom) {
        String normalized = normalize(symptom);
        if (normalized.isEmpty()) {
            return null;
        }
        Match best = null;
        for (Compiled rule : compiled) {
            List<String> hits = rule.keywords().stream().filter(normalized::contains).toList();
            if (hits.isEmpty()) {
                continue;
            }
            // 严格大于：持平不替换，于是排在前面的科室赢下并列 —— 这就是类注释里那条语义
            if (best == null || hits.size() > best.matchedKeywords().size()) {
                best = new Match(rule.department(), hits);
            }
        }
        return best;
    }

    /** 规则表里引用到的科室 code，按文件顺序。启动时拿它校验这些科室真的存在。 */
    public List<String> departmentCodes() {
        return compiled.stream().map(Compiled::department).distinct().toList();
    }

    public Duration cacheTtl() {
        return cacheTtl;
    }

    public int doctorWindowDays() {
        return doctorWindowDays;
    }
}
