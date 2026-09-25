package com.onlinehospital.integration;

import com.onlinehospital.ai.LlmClient;
import com.onlinehospital.domain.entity.Department;
import com.onlinehospital.repository.DepartmentRepository;
import com.onlinehospital.service.triage.TriageOutcome;
import com.onlinehospital.service.triage.TriageOutcome.MatchedBy;
import com.onlinehospital.service.triage.TriageRules;
import com.onlinehospital.service.triage.TriageService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 科室命中：拿一组**标注好的症状样本**问一遍 {@link TriageService}，看首推科室对不对。
 *
 * <h2>这个测试同时是两个东西</h2>
 *
 * <ol>
 *   <li><b>科室命中率的度量</b> —— 有一组带人工标注的样本，因此「Top-1 是多少」是可回答的，
 *       而不是一句没有分母的话。引用这个数时必须**带着 n**。</li>
 *   <li><b>{@code triage-rules.yaml} 的回归测试</b> —— 改一个关键词、加一个同义词，
 *       跑一遍就知道有没有把本来对的打坏。这是这份样本集最日常的价值。</li>
 * </ol>
 *
 * <h2>它度量的是「对的有多对」，不是「覆盖有多广」</h2>
 *
 * {@link #RULE_COVERED} 里的每一条都落在规则表的关键词上，所以它测的是
 * <b>规则表里每一个词归类得对不对</b>（人写的表，每个词的科室都是一个明确的判断，
 * 归类错了就是内容 bug），**不是**规则表能覆盖多少种说法。
 * 真实患者不会按关键词表说话 —— 「心里发慌」不含「心慌」、「往上返酸水」不含「反酸」，
 * 这两类都在 {@link #OUT_OF_SCOPE} 里，它们说明的是**覆盖面的边界在哪**，
 * 而不是命中率有多低。覆盖面靠模型兜底补，那部分要在有真 key 的环境里单独量。
 *
 * <h2>为什么必须跑真 MySQL</h2>
 *
 * 分诊的结论最终要落到「库里真的存在这个科室」上（{@code enabledByCode}）。
 * 用假仓库测的话，「规则表写了一个库里没有的 code」这条路径永远走不到 ——
 * 而那正是这份 YAML 最可能的错法：写的是 {@code CARDIOLOGY} 还是 {@code CARDIO}，
 * 只有查一遍才知道。
 */
@SpringBootTest
@EnabledIf("mysqlReachable")
class TriageTop1IntegrationTest {

    private static final String MYSQL_HOST = env("MYSQL_HOST", "localhost");
    private static final String MYSQL_PORT = env("MYSQL_PORT", "13306");
    private static final String MYSQL_DB = env("MYSQL_DATABASE", "online_hospital");

    /**
     * 一条标注样本。
     *
     * @param symptom         患者可能怎么写这句话。措辞尽量自然，不要照抄关键词表的写法
     * @param expectedCode    按临床判断应当去的科室 code
     * @param why             这个标注的理由 —— 标注集最怕的是「为什么标成这个」没人记得
     */
    private record Sample(String symptom, String expectedCode, String why) {
    }

    /**
     * 规则表覆盖到的样本。期望值 = **临床判断**，不是「关键词指向哪儿」——
     * 照抄关键词表就变成了自己测自己，那样这个测试对内容错误完全无感。
     */
    private static final List<Sample> RULE_COVERED = List.of(
            new Sample("最近老是胸闷，特别是晚上躺下的时候", "CARDIO", "胸闷是心内科的典型主诉，与呼吸科的胸闷按并列取靠前的"),
            new Sample("心慌得厉害，手放胸口能感觉到跳得很快", "CARDIO", "心慌/心悸归心内科"),
            new Sample("心悸，一阵一阵的", "CARDIO", "同上"),
            new Sample("血压高，一直吃着药想复查一下", "CARDIO", "血压管理在心血管内科"),
            new Sample("心跳快，坐着不动也九十多", "CARDIO", "心动过速先看心内科"),
            new Sample("心绞痛，含了硝酸甘油才缓过来", "CARDIO", "典型心绞痛"),
            new Sample("下肢水肿，鞋子都穿不进去", "CARDIO", "心源性水肿先排心内科"),

            new Sample("咳嗽两周了，晚上更厉害", "RESP", "慢性咳嗽归呼吸内科"),
            new Sample("咳嗽还有咳痰，痰是黄的", "RESP", "咳痰是呼吸道的"),
            new Sample("嗓子疼，吞口水都疼", "RESP", "咽痛在呼吸内科看"),
            new Sample("哮喘老毛病，这两天又犯了", "RESP", "哮喘归呼吸内科"),
            new Sample("呼吸困难，走几步就得停下来", "RESP", "气促/呼吸困难归呼吸内科"),
            new Sample("感冒了，流鼻涕打喷嚏", "RESP", "上呼吸道感染"),
            new Sample("晚上打鼾特别响，家里人受不了", "RESP", "睡眠呼吸问题先看呼吸内科"),
            new Sample("肺炎刚出院，想复查一下", "RESP", "肺部感染随访"),

            new Sample("胃痛，吃完饭更明显", "GASTRO", "上腹痛归消化内科"),
            new Sample("反酸烧心，躺下就往上返", "GASTRO", "反流症状"),
            new Sample("拉肚子三天了，一天五六次", "GASTRO", "急性腹泻"),
            new Sample("便秘，四五天一次", "GASTRO", "排便习惯改变"),
            new Sample("肚子疼，一阵一阵的绞痛", "GASTRO", "腹痛归消化内科"),
            new Sample("恶心呕吐，吃什么都吐", "GASTRO", "恶心呕吐归消化内科"),
            new Sample("黑便，昨天开始的", "GASTRO", "消化道出血的典型表现，急诊级"),

            new Sample("多饮多尿，一天喝好几壶水", "ENDO", "三多一少，糖尿病典型"),
            new Sample("血糖高，想调一下药", "ENDO", "血糖管理在内分泌科"),
            new Sample("手抖，端杯子都端不稳", "ENDO", "震颤先排甲状腺功能"),
            new Sample("怕冷，别人穿单衣我要穿棉袄", "ENDO", "怕冷/怕热是甲状腺功能的常见主诉"),
            new Sample("脖子肿了一块，同事说我眼睛也有点突", "ENDO", "甲状腺肿伴突眼"),
            new Sample("体重下降，半年瘦了十几斤", "ENDO", "非刻意减重先查内分泌"));

    /**
     * 表外样本：**规则表够不到**，其中多数在 V3 的四个科室里也没有对应的科。
     *
     * <p>它们在这里的作用是把「覆盖面的边界」写下来 —— 「失眠」「腰酸」「皮疹」
     * 这类主诉规则表一条都不命中，默认配置（无 key）下会答「没匹配到」。
     * 这不是缺陷，是这份 YAML 的已知边界；它红了只说明边界动了。
     */
    private static final List<Sample> OUT_OF_SCOPE = List.of(
            new Sample("最近总是失眠，翻来覆去睡不着", null, "V3 没有精神心理科"),
            new Sample("脚上起了个鸡眼，走路疼", null, "V3 没有皮肤/骨科"),
            new Sample("眼睛干涩，看电脑久了模糊", null, "V3 没有眼科"),
            new Sample("腰部酸痛，弯腰困难", null, "V3 没有骨科"),
            new Sample("皮肤起红疹，很痒", null, "V3 没有皮肤科"),
            new Sample("月经不调，推迟了两个月", null, "V3 没有妇科"),
            new Sample("心里发慌，坐立不安", null, "临床上是心内科，但「心里发慌」不含关键词「心慌」—— 措辞边界"),
            new Sample("吃完饭老是往上返酸水", null, "临床上是消化内科，但「返酸水」不含关键词「反酸」—— 措辞边界"));

    @DynamicPropertySource
    static void pointAtTheDevInfra(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> "jdbc:mysql://%s:%s/%s".formatted(MYSQL_HOST, MYSQL_PORT, MYSQL_DB)
                + "?useUnicode=true&characterEncoding=UTF-8&serverTimezone=Asia/Shanghai"
                + "&allowPublicKeyRetrieval=true&useSSL=false");
        registry.add("spring.datasource.username", () -> env("MYSQL_USER", "root"));
        registry.add("spring.datasource.password", () -> env("MYSQL_PASSWORD", "root123"));
        registry.add("spring.data.redis.port", () -> env("REDIS_PORT", "16379"));
        registry.add("xxl.job.enabled", () -> "false");
    }

    @Autowired
    private TriageService triageService;
    @Autowired
    private TriageRules rules;
    @Autowired
    private DepartmentRepository departmentRepository;
    @Autowired
    private LlmClient llmClient;
    @Autowired
    private StringRedisTemplate redis;

    /**
     * 清掉分诊缓存。
     *
     * <p>不清的话，一次 {@code LLM_ENABLED=true} 的手工跑会把模型结论留在 Redis 里 24 小时，
     * 之后 {@code matchedBy} 会变成 {@code LLM} 而不是 {@code RULE} —— 断言就在
     * 「上一次谁跑过」上飘。缓存是跨进程共享状态，测试必须自己负责把它清干净。
     */
    @BeforeEach
    void clearTriageCache() {
        Set<String> keys = redis.keys("oh:triage:symptom:*");
        if (keys != null && !keys.isEmpty()) {
            redis.delete(keys);
        }
    }

    @Test
    @DisplayName("规则表里每一个关键词的科室都真的存在 —— 写错 code 只有查库才发现")
    void everyRuleDepartmentActuallyExists() {
        Set<String> enabled = departmentRepository.findByEnabledTrueOrderByIdAsc().stream()
                .map(Department::getCode)
                .collect(java.util.stream.Collectors.toSet());

        // 这条断言顶替了一个启动期校验：规则表是配置文件，写错一个 code
        // 的症状不是「启动失败」而是「那个科永远推不出来」，安静得没人会注意
        assertThat(rules.departmentCodes()).as("triage-rules.yaml 里引用的科室 code").isNotEmpty()
                .allSatisfy(code -> assertThat(enabled)
                        .as("规则表引用了库里不存在或已停用的科室 %s", code)
                        .contains(code));
    }

    @Test
    @DisplayName("科室命中 Top-1：规则表覆盖的样本必须**全部**命中，命中即来自规则表")
    void theTop1RateOverTheLabelledRuleCoveredSet() {
        List<String> misses = new java.util.ArrayList<>();
        for (Sample sample : RULE_COVERED) {
            TriageOutcome outcome = triageService.suggest(sample.symptom());
            String actual = outcome.department() == null ? null : outcome.department().getCode();
            if (!sample.expectedCode().equals(actual)) {
                misses.add("[%s] 期望 %s 实际 %s（%s）".formatted(
                        sample.symptom(), sample.expectedCode(), actual, sample.why()));
            }
            // 这条与 LLM 开关无关：规则命中在模型之前，开着模型也轮不到它
            assertThat(outcome.matchedBy())
                    .as("「%s」应当由规则表直接命中 —— 命中了却走到模型，说明关键词被删了或改了",
                            sample.symptom())
                    .isEqualTo(MatchedBy.RULE);
        }

        int n = RULE_COVERED.size();
        double top1 = (n - misses.size()) / (double) n;
        System.out.printf("【科室命中 Top-1】规则覆盖样本 n=%d，命中 %d，Top-1=%.4f%n", n, n - misses.size(), top1);
        misses.forEach(miss -> System.out.println("    ✗ " + miss));

        assertThat(misses)
                .as("规则表的每一条都是人写下的判断，命中却不是标注科室就说明那个词归类错了")
                .isEmpty();
        assertThat(top1).as("Top-1 的下限：这是人写的表，允许的下限就是「全对」").isEqualTo(1.0d);
    }

    @Test
    @DisplayName("表外样本不会由规则表作答 —— 边界在这儿，不在别处")
    void outOfScopeSymptomsAreNotAnsweredByTheRuleTable() {
        int abstained = 0;
        for (Sample sample : OUT_OF_SCOPE) {
            TriageOutcome outcome = triageService.suggest(sample.symptom());

            // 与 LLM 开关无关的那一半：规则表够不到的就绝不该是 RULE
            assertThat(outcome.matchedBy())
                    .as("「%s」不在关键词表里（%s），不该被判成规则命中", sample.symptom(), sample.why())
                    .isNotEqualTo(MatchedBy.RULE);

            if (outcome.department() == null) {
                abstained++;
            }
        }

        int n = OUT_OF_SCOPE.size();
        System.out.printf("【表外样本】n=%d，无结论 %d%n", n, abstained);

        if (!llmClient.enabled()) {
            // 默认配置（app.llm.enabled=false）：规则表没覆盖时唯一的正确答案是「没匹配到」。
            // 模型开着时这条不成立 —— 那时判断权交给了模型，由上面的 isNotEqualTo(RULE) 兜住。
            assertThat(abstained).as("没有模型兜底时，表外症状的正确答案就是如实说没匹配到").isEqualTo(n);
        }
    }

    private static String env(String key, String fallback) {
        String value = System.getenv(key);
        return value == null || value.isBlank() ? fallback : value;
    }

    /** 闸门。本类不继承 {@code DevInfraHttpSupport}，所以它得自己有一份。 */
    @SuppressWarnings("unused")
    static boolean mysqlReachable() {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(MYSQL_HOST, Integer.parseInt(MYSQL_PORT)), 500);
            return true;
        } catch (Exception ex) {
            return false;
        }
    }
}
