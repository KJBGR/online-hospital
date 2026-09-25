package com.onlinehospital.service.review;

import com.fasterxml.jackson.databind.JsonNode;
import com.onlinehospital.ai.LlmClient;
import com.onlinehospital.ai.LlmUnavailableException;
import com.onlinehospital.domain.entity.Drug;
import com.onlinehospital.domain.entity.PrescriptionItem;
import com.onlinehospital.domain.enums.InteractionSeverity;
import com.onlinehospital.domain.enums.ReviewDimension;
import com.onlinehospital.domain.enums.ReviewVerdict;
import com.onlinehospital.repository.DrugInteractionRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * 语义审方维度：把整张处方交给模型做一次整体合理性判断。
 *
 * <b>它补的是本地三维覆盖不到的缝。</b>{@link InteractionReviewer} 查的是登记过的
 * 两两相互作用、{@link DosageReviewer} 比的是日剂量上限、{@link IndicationReviewer}
 * 做的是禁忌关键词的子串匹配（它自己的注释里就写着「胃溃疡病史阴性会被误命中」）。
 * 三者都是「查表命中」式判断，对用法途径与诊断的组合、特殊人群、以及表里没登记过的
 * 组合无能为力 —— 这一维就是用模型的常识去盖那一块。
 *
 * <b>它不是「更权威的第四维」，而是一维多出来的证据。</b>最终处置仍由
 * {@link ReviewAggregator} 按显式规则汇总：它给 BLOCK 会驳回，给 WARN 会把风险抬到
 * MEDIUM 进复核队列，**它跑挂了先走一次本地保守兜底，兜底也出不了确定结论就是 ERROR，
 * 处方留在待审转人工，绝不降级成 PASS**。
 *
 * <b>刻意不把本地维度的结论写进提示词。</b>「让模型看到前面查到了什么」看着能省 token、
 * 避免重复劳动，但代价是**锚定**：本地全 PASS 时它会倾向于也跟着 PASS，
 * 而它存在的意义恰恰是盖住本地规则漏掉的那一块 —— 在安全系统里，
 * 一个被同伴意见带偏的审方者比一个多花 300 token 的审方者危险得多。
 * 它拿到的是**事实**（剂量、日上限、已登记禁忌），不是**别人的判断**，原因是
 * 「只根据给出的处方信息判断」这条系统提示词必须真的成立。
 *
 * 若哪天要加，必须先能量出「加上之后 BLOCK 召回率变化」—— 需要真实模型的成对评测，
 * 不是看几句输出觉得合理就上。目前没有这个数据，所以不加。
 *
 * <h2>模型不可用时的收敛式降级（{@link #conservativeFallback}）</h2>
 *
 * <b>这个降级只加严、不放行：它可能产出的取值只有 BLOCK 与 ERROR 两种。</b>
 * 降级路径上任何一个「不确定」都按 ERROR 处理，绝不落成 PASS 或 WARN ——
 * 后两者相对 ERROR 都是**放松**（WARN 会把处方放行成 APPROVED+MEDIUM，PASS 直接放行），
 * 那正是 fail-closed 最不能出的一类错：上游挂了，于是风险处方被放出去。
 *
 * <b>它兜的是什么：本地多跳严重路径。</b>{@link InteractionReviewer} 对多跳只提示不判定
 * （它的类注释与 {@link DrugInteractionRepository#findReachableWithin} 都写了这条边界：
 * 传导路径的临床证据强度弱于直接边，拿它阻断会大面积误伤）。那个边界在**有模型**时是合理的
 * —— 模型正好补这块缝。可是模型一挂，这块缝就敞着了：一条 MAJOR 的
 * 「A → 中间体 → C」路径既不会被直接边判定，也不再有人看它，
 * 而这张处方的其余三维全是 PASS，{@code PhaseGate.UNLESS_ALREADY_DECIDED} 才会放行到这一维。
 * 兜底要做的就是在这一刻把这条路径捡起来。
 *
 * <b>诚实边界：它绝大多数时候仍然落到 ERROR。</b>能走到这一维的前提是本地三维**没有**
 * BLOCK/ERROR；再往下还要恰好存在一条 MAJOR/CONTRAINDICATED 的**多跳**
 * （深度 ≥ 2、且中间体不在处方内）路径 —— 这在真实处方里是少数。
 * 所以它的价值是「让 fail-closed 的阶梯完整、把最后一块有据可查的缝补上」，
 * <b>不是「降级之后仍能拦住大部分风险」</b>：后者不成立，别这么写。
 * 真正的兜底仍然是人 —— 出不了确定结论就转人工，这条路一次都没被动过。
 *
 * 判定模型返回值的三条约定：
 * <ul>
 *   <li>只认 PASS / WARN / BLOCK 三个词。模型答了别的（包括答 ERROR）一律按「没拿到结论」处理。</li>
 *   <li><b>不套用「不认识就当 BLOCK」那条规矩</b>（{@link IndicationReviewer} 用的是它）。
 *       那边的关键词出自我们自己的禁忌表，读不出来说明数据坏了，所以偏向阻断；
 *       这边的取值出自模型的自由输出，读不懂只说明这次输出不可用，
 *       按 BLOCK 记会把一次格式抖动变成一次自动驳回，而驳回是要医生改方重提的。</li>
 *   <li>分数由我们算，不采信模型自报的分 —— 它给的分没有校准过，而 score 要进复核排序。</li>
 * </ul>
 */
@Component
public class SemanticReviewer implements DimensionReviewer {

    /**
     * 系统提示词。三句话对应三件真实会出问题的事：
     * 「不要引入处方里没有的疾病」防幻觉，不确定给 WARN 是漏判/误判代价不对称，
     * 「只返回 JSON」是给 {@code LlmJson} 省掉剥围栏的活（它仍然会兜）。
     */
    static final String SYSTEM_PROMPT = """
            你是互联网医院的处方审核助手。你的结论会影响处方能否发出，请严格遵守：
            1. 只根据下面给出的处方信息判断，不要引入处方里没有提到的疾病、用药或检查结果。
            2. 信息不足或把握不大时给 WARN，不要给 PASS。漏判的代价是病人吃错药，误判的代价是药师多看一眼。
            3. 只返回一个 JSON 对象，不要 markdown 围栏、不要解释文字，格式固定为：
            {"verdict":"PASS|WARN|BLOCK","reason":"一句话中文理由，不超过 60 字"}
            取值含义：PASS=用法用量与适应症整体合理；WARN=有值得药师留意之处但不构成明确禁忌；
            BLOCK=存在明确禁忌或严重风险（配伍禁忌、超量、诊断禁忌等），必须由医生修改。
            """;

    private static final int REASON_MAX = 300;
    private static final int RAW_MAX = 800;

    /**
     * 兜底只认这两档严重度。MODERATE 不在里面是刻意的：它的判定是 WARN，
     * 而 WARN 是相对 ERROR 的**放松**（APPROVED+MEDIUM 会被放行），
     * 兜底不放松任何东西 —— 够不到 BLOCK 就什么都不说，交回 ERROR 转人工。
     */
    private static final EnumSet<InteractionSeverity> SEVERE =
            EnumSet.of(InteractionSeverity.MAJOR, InteractionSeverity.CONTRAINDICATED);

    private static final Logger log = LoggerFactory.getLogger(SemanticReviewer.class);

    private final LlmClient llmClient;

    /**
     * 兜底查多跳路径用。**可以为 null** —— 见下面那个一参构造器。
     */
    private final DrugInteractionRepository interactionRepository;

    private final int maxDepth;

    /**
     * 一参构造器：给不走 Spring 的调用方（{@code SemanticReviewerTest} 有十来处直接 new 它）。
     *
     * <p><b>它构造出来的实例没有图可查，因此降级时必然落到 ERROR。</b>这不是「测试版行为」，
     * 是如实的语义：查不到多跳路径本来就不该下结论，而这里连查都查不了。
     * 也就是说这个构造器走的是**严格弱于** Spring 那条路的行为（少一个兜底机会，
     * 但绝不会多放行一张处方），所以既有测试的期望值不需要改。
     */
    public SemanticReviewer(LlmClient llmClient) {
        this(llmClient, null, 0);
    }

    /**
     * Spring 用这个。
     *
     * <p>{@code @Autowired} 是必须的：有两个构造器时 Spring 不会替你猜哪一个用于装配，
     * 歧义的结果是启动直接失败。{@code maxDepth} 与 {@link InteractionReviewer} 读同一个键，
     * 兜底看到的路径范围必须与那一维呈现给医师的范围一致。
     */
    @Autowired
    public SemanticReviewer(LlmClient llmClient,
                            DrugInteractionRepository interactionRepository,
                            @Value("${app.review.interaction.max-depth:2}") int maxDepth) {
        this.llmClient = llmClient;
        this.interactionRepository = interactionRepository;
        this.maxDepth = maxDepth;
    }

    @Override
    public ReviewDimension dimension() {
        return ReviewDimension.SEMANTIC;
    }

    @Override
    public ReviewDimensionResult review(ReviewContext context) {
        long startedAt = System.currentTimeMillis();

        // 关着的时候连提示词都不生成。走一遍构造再让客户端抛 DISABLED 也能得到同样的结论，
        // 但那样每次审方都会在日志里留一行「调用失败」，把真正的故障淹掉。
        if (!llmClient.enabled()) {
            return ReviewDimensionResult.skipped(ReviewDimension.SEMANTIC, elapsed(startedAt),
                    "app.llm.enabled=false，语义审方未启用");
        }

        try {
            JsonNode node = llmClient.chatJson(SYSTEM_PROMPT, userPrompt(context));
            return conclude(node, elapsed(startedAt));
        } catch (LlmUnavailableException ex) {
            long latency = elapsed(startedAt);
            if (ex.reason() == LlmUnavailableException.Reason.DISABLED) {
                // 与上面的 enabled() 判断重复，但这里是有意留的：将来若改成热更新开关，
                // 这条路仍然对，不会让一个「被关掉」变成一次 ERROR。
                return ReviewDimensionResult.skipped(ReviewDimension.SEMANTIC, latency,
                        "模型调用被配置关闭：" + ex.getMessage());
            }
            return conservativeFallback(context, ex, latency);
        }
    }

    /**
     * 模型不可用时的处置。**只有两个出口：BLOCK 或 ERROR。**
     *
     * <p>BLOCK 的判据全部来自本地表（多跳严重路径），因此它是一条**确定**的结论，
     * 与模型在不在无关；拿不到这样的证据就如实报 ERROR 转人工，
     * 而不是编一个「大概没事」出来。
     *
     * <p>细节里一定带上原始失败原因：这条记录将来要回答「这次为什么没有模型意见」，
     * 而「语义维 BLOCK 但理由是兜底」和「语义维 BLOCK 因为模型这么说」是两件要被区别对待的事。
     */
    private ReviewDimensionResult conservativeFallback(ReviewContext context,
                                                       LlmUnavailableException failure,
                                                       long latencyMs) {
        Optional<List<Map<String, Object>>> paths = severeMultiHopPaths(context);
        if (paths.isEmpty()) {
            return ReviewDimensionResult.failed(ReviewDimension.SEMANTIC, latencyMs,
                    "语义审方未得出结论（" + failure.reason() + "）：" + failure.getMessage()
                            + "；本地保守兜底也没有查到明确的严重风险路径，转人工");
        }

        List<Map<String, Object>> detail = new ArrayList<>();
        Map<String, Object> note = new LinkedHashMap<>();
        note.put("fallback", "模型不可用，改用本地多跳严重路径兜底判定");
        note.put("failureReason", String.valueOf(failure.reason()));
        note.put("failureMessage", failure.getMessage());
        note.put("pathCount", paths.get().size());
        detail.add(note);
        detail.addAll(paths.get());

        log.warn("语义审方降级：模型不可用（{}），由本地多跳严重路径判为 BLOCK，路径 {} 条",
                failure.reason(), paths.get().size());

        return new ReviewDimensionResult(ReviewDimension.SEMANTIC, ReviewVerdict.BLOCK,
                scoreOf(ReviewVerdict.BLOCK), detail, latencyMs);
    }

    /**
     * 收敛式降级：模型这条路断了，用**本地已有的数据**再查一次，只在能给出确定结论时才下结论。
     *
     * <p><b>「只有两种取值」这件事是结构上保证的，不是靠自觉</b>：下面这个方法返回
     * {@code Optional}，出不来就是 empty，调用方只有「BLOCK」和「ERROR」两支可走 ——
     * 想在这里产出 PASS/WARN 得先改掉这个签名。安全相关的约束一旦只写在注释里，
     * 下一个人重构时就会顺手越过它。
     *
     * <p>它查的是 {@link DrugInteractionRepository#findReachableWithin}，与
     * {@link InteractionReviewer} 同一个查询 —— 区别只在**拿它做什么**：
     * 那边标成提示放进明细、不参与判定（有模型时这是对的），
     * 这边在模型缺席时把它当作唯一的确定证据。这条差异是刻意的，不是不一致。
     * 深度 1 的路径在这里被跳过：它就是直接边，而直接边若到了 MAJOR/CONTRAINDICATED，
     * {@code PhaseGate.UNLESS_ALREADY_DECIDED} 根本不会让这一维跑起来。
     *
     * @return 空 = 拿不到确定结论（调用方保持 ERROR 转人工）
     */
    private Optional<List<Map<String, Object>>> severeMultiHopPaths(ReviewContext context) {
        if (interactionRepository == null) {
            return Optional.empty();
        }
        List<Long> drugIds = context.drugIds();
        if (drugIds.size() < 2) {
            return Optional.empty();
        }

        List<Map<String, Object>> hits = new ArrayList<>();
        try {
            for (DrugInteractionRepository.InteractionPath path
                    : interactionRepository.findReachableWithin(drugIds, maxDepth)) {
                if (path.getDepth() == null || path.getDepth() <= 1) {
                    continue;
                }
                InteractionSeverity severity = severityOf(path.getSeverity());
                if (severity == null || !SEVERE.contains(severity)) {
                    continue;
                }
                // 明细要写清「凭什么这么判」，否则药师看到一行 SEMANTIC=BLOCK
                // 既无法确认也无法反驳 —— 与 conclude() 里留模型原话是同一个理由。
                Map<String, Object> hit = new LinkedHashMap<>();
                hit.put("fallback", "模型不可用时由本地多跳路径判定，未经模型复核");
                hit.put("direct", false);
                hit.put("depth", path.getDepth());
                hit.put("fromDrugId", path.getFromDrugId());
                hit.put("fromDrugName", context.drugName(path.getFromDrugId()));
                hit.put("toDrugId", path.getToDrugId());
                hit.put("toDrugName", context.drugName(path.getToDrugId()));
                hit.put("severity", severity.name());
                hit.put("mechanism", path.getMechanism());
                hit.put("description", path.getDescription());
                hits.add(hit);
            }
        } catch (RuntimeException ex) {
            // 模型与数据库同时不可用是可能的（同一台宿主机、同一个网络抖动）。
            // 这里必须自己吞掉：让它冒出去会让 review() 抛异常，而那时候
            // 「这一维到底跑没跑」在结果里就没有记录了 —— 明细比栈更重要。
            log.warn("语义审方降级时查多跳路径失败，本次只能转人工：drugIds={}", drugIds, ex);
            return Optional.empty();
        }
        return hits.isEmpty() ? Optional.empty() : Optional.of(hits);
    }

    /**
     * 严重度取自我们自己的表，但它是从原生查询里以字符串回来的。
     * 读不出来的取值**不给结论**（返回 null → 调用方跳过它）：
     * 兜底只加严，猜不出严重度就不猜 —— 猜宽了是放行，猜严了是把一次数据损坏变成一次驳回。
     */
    private static InteractionSeverity severityOf(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return InteractionSeverity.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            log.warn("drug_interaction.severity 出现未知取值 '{}'，本次兜底忽略这条路径", raw);
            return null;
        }
    }

    private ReviewDimensionResult conclude(JsonNode node, long latencyMs) {
        String rawVerdict = node.path("verdict").asText("");
        ReviewVerdict verdict = tryParse(rawVerdict);
        if (verdict == null) {
            return ReviewDimensionResult.failed(ReviewDimension.SEMANTIC, latencyMs,
                    "模型给出的结论无法识别: '" + truncate(rawVerdict, 40)
                            + "'（只认 PASS/WARN/BLOCK），原文: " + truncate(node.toString(), RAW_MAX));
        }

        // 明细原样留着模型的原话：这份记录的作用就是让药师能复核「它凭什么这么判」。
        // 没有它，一行 SEMANTIC=BLOCK 是无法反驳也无法确认的。
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("verdict", verdict.name());
        detail.put("reason", truncate(node.path("reason").asText(""), REASON_MAX));
        detail.put("model", llmClient.model());
        detail.put("raw", truncate(node.toString(), RAW_MAX));

        return new ReviewDimensionResult(ReviewDimension.SEMANTIC, verdict, scoreOf(verdict),
                List.of(detail), latencyMs);
    }

    /**
     * 只认三个取值，其余一律 null（调用方转成 ERROR）。
     *
     * 用显式 switch 而不是 {@code ReviewVerdict.valueOf}：后者会把 "ERROR" 与 "SKIPPED"
     * 也解析成功 —— 那两个是**我们自己的执行状态**，不是模型能给的结论，
     * 一旦让模型写出 ERROR，汇总那层就会把它读成「根本没审」。
     */
    private static ReviewVerdict tryParse(String raw) {
        if (raw == null) {
            return null;
        }
        return switch (raw.trim().toUpperCase(Locale.ROOT)) {
            case "PASS" -> ReviewVerdict.PASS;
            case "WARN" -> ReviewVerdict.WARN;
            case "BLOCK" -> ReviewVerdict.BLOCK;
            default -> null;
        };
    }

    private static int scoreOf(ReviewVerdict verdict) {
        return switch (verdict) {
            case BLOCK -> 100;
            case WARN -> 40;
            case PASS -> 0;
            // 这个维度永远不会产出 ERROR/SKIPPED 走到这里（上面的分支已经拦掉），
            // 留着是为了将来加取值时编译能报错，而不是静默给 0 分。
            case ERROR, SKIPPED -> 0;
        };
    }

    /**
     * 组装用户提示词。
     *
     * 用带标签的纯文本而不是 JSON：模型读它更稳，人排障时直接看日志也能看懂。
     * 提示词里给的每一条都是我们库里的事实（剂量、次数、天数、已登记禁忌、日上限），
     * 目的是让模型在事实上做推论，而不是让它去回忆某个药的标准剂量 ——
     * 后者是它最容易记错、而我们最容易被一段流畅的错话骗过去的地方。
     */
    static String userPrompt(ReviewContext context) {
        StringBuilder prompt = new StringBuilder(512);
        prompt.append("【主诉】").append(blankToDash(context.chiefComplaint())).append('\n');
        prompt.append("【处方明细】\n");

        int index = 1;
        for (PrescriptionItem item : context.items()) {
            Drug drug = context.drugs().get(item.getDrugId());
            prompt.append(index++).append(". ")
                    .append(context.drugName(item.getDrugId()));
            if (drug != null && drug.getSpec() != null && !drug.getSpec().isBlank()) {
                prompt.append("（").append(drug.getSpec().trim()).append("）");
            }
            prompt.append("：单次 ").append(number(item.getDosage())).append(blankToDash(item.getDosageUnit()))
                    .append("，每日 ").append(number(item.getTimesPerDay())).append(" 次")
                    .append("，共 ").append(number(item.getDurationDays())).append(" 天")
                    .append("，途径 ").append(blankToDash(item.getRoute()))
                    .append("，开药总量 ").append(number(item.getQuantity()));
            if (drug != null && drug.getMaxDailyDose() != null) {
                prompt.append("；该药登记日上限 ").append(number(drug.getMaxDailyDose()))
                        .append(blankToDash(drug.getDoseUnit()));
            }
            prompt.append('\n');
            if (drug != null && drug.getContraindications() != null && !drug.getContraindications().isEmpty()) {
                prompt.append("   已登记禁忌：").append(describe(drug.getContraindications())).append('\n');
            }
        }
        return prompt.toString();
    }

    private static String describe(List<Map<String, Object>> contraindications) {
        StringBuilder text = new StringBuilder();
        for (Map<String, Object> entry : contraindications) {
            if (!text.isEmpty()) {
                text.append("；");
            }
            text.append(entry.get("keyword"));
            if (entry.get("verdict") != null) {
                text.append('(').append(entry.get("verdict")).append(')');
            }
            if (entry.get("note") != null) {
                text.append(' ').append(entry.get("note"));
            }
        }
        return text.toString();
    }

    /** 数值取原始写法（{@code 0.250} 就写 0.250），不做单位换算也不四舍五入。 */
    private static String number(Object value) {
        return value == null ? "未知" : String.valueOf(value);
    }

    private static String blankToDash(String value) {
        return value == null || value.isBlank() ? "未提供" : value.trim();
    }

    private static String truncate(String text, int max) {
        if (text == null) {
            return "";
        }
        return text.length() <= max ? text : text.substring(0, max) + "...";
    }

    private static long elapsed(long startedAt) {
        return System.currentTimeMillis() - startedAt;
    }
}
