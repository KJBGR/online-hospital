package com.onlinehospital.service.triage;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.onlinehospital.ai.LlmClient;
import com.onlinehospital.ai.LlmUnavailableException;
import com.onlinehospital.common.BizException;
import com.onlinehospital.common.ErrorCode;
import com.onlinehospital.common.Hashes;
import com.onlinehospital.config.RedisKeys;
import com.onlinehospital.domain.entity.Department;
import com.onlinehospital.domain.entity.Schedule;
import com.onlinehospital.domain.entity.SysUser;
import com.onlinehospital.domain.enums.ScheduleStatus;
import com.onlinehospital.repository.DepartmentRepository;
import com.onlinehospital.repository.ScheduleRepository;
import com.onlinehospital.repository.SysUserRepository;
import com.onlinehospital.service.triage.TriageOutcome.DoctorPick;
import com.onlinehospital.service.triage.TriageOutcome.MatchedBy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * 分诊：把一句症状变成「推荐科室 + 可约医生」。
 *
 * <h2>三级，按顺序，能早返回就早返回</h2>
 * <ol>
 *   <li><b>规则表</b>（{@link TriageRules}）：关键词查表，<b>零模型调用</b>。这是绝大多数请求
 *       该走的路径，也是这个接口能在没有 key 的环境里正常工作的原因。</li>
 *   <li><b>缓存</b>：只缓存**模型给出的结论**。规则命中本来就零成本，缓存它只会多一次
 *       Redis 往返和一个失效面；而模型结论缓存住才是「同一个症状第二次来不再花 token」。</li>
 *   <li><b>模型</b>（{@link LlmClient#chatJson}）：只从**库里现查的科室清单**里挑一个。</li>
 * </ol>
 *
 * <h2>它不做的事</h2>
 * <p><b>不诊断。</b>模型的提示词里写死了「只返回科室 code」，返回值还要在库里查得到才算数 ——
 * 模型编一个不存在的科室时这里判未命中，而不是把那个字符串透给前端。
 *
 * <p><b>不阻断任何流程。</b>这只是推荐：患者仍然要自己选医生挂号，{@code ConsultationService}
 * 那条「挂号时就选定了医生、不设分诊空窗期」的链路一个字都没改。所以这个接口失败（模型挂了、
 * 规则表没覆盖）的正确表现是如实说「没匹配到」，而不是 5xx —— 患者不该因为推荐服务出问题
 * 就连科室列表都看不到。
 *
 * <p><b>不落库。</b>结论不进任何表，因此这个功能不会给库带来新的写入面，也不需要新的迁移。
 */
@Service
public class TriageService {

    private static final Logger log = LoggerFactory.getLogger(TriageService.class);

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /**
     * 系统提示词。三句话各挡一件事：
     * 「只能从清单里选」挡幻觉科室，「信息不足就返回空」挡硬猜（分错的科让人白跑一趟），
     * 「只返回 JSON」是给 {@code LlmJson} 省掉剥围栏的活（它仍然会兜）。
     */
    static final String SYSTEM_PROMPT = """
            你是互联网医院的分诊助手，任务是把患者自述的症状归到一个科室。
            严格遵守：
            1. 只能从下面给出的科室清单里选一个，返回它的 code。不要编造清单之外的科室，
               也不要给出病名、诊断或用药建议 —— 你只做分诊，不做诊断。
            2. 信息不足以判断时把 code 返回成空字符串，不要硬猜。分错科会让患者白跑一趟。
            3. 只返回一个 JSON 对象，不要 markdown 围栏、不要解释文字，格式固定为：
            {"code":"科室code 或 空字符串","reason":"一句话中文理由，不超过 40 字"}
            """;

    /** 自述长度上限。不加这个的话，一句几万字的输入会原样进提示词，直接顶到模型的输入上限。 */
    private static final int SYMPTOM_MAX = 200;

    /** 理由只用于展示，截断即可 —— 但它会进 Redis 缓存与响应体，不能让它无限长。 */
    private static final int REASON_MAX = 100;

    private final TriageRules rules;
    private final DepartmentRepository departmentRepository;
    private final ScheduleRepository scheduleRepository;
    private final SysUserRepository sysUserRepository;
    private final LlmClient llmClient;
    private final StringRedisTemplate redis;

    public TriageService(TriageRules rules,
                         DepartmentRepository departmentRepository,
                         ScheduleRepository scheduleRepository,
                         SysUserRepository sysUserRepository,
                         LlmClient llmClient,
                         StringRedisTemplate redis) {
        this.rules = rules;
        this.departmentRepository = departmentRepository;
        this.scheduleRepository = scheduleRepository;
        this.sysUserRepository = sysUserRepository;
        this.llmClient = llmClient;
        this.redis = redis;
    }

    public TriageOutcome suggest(String symptom) {
        if (symptom == null || symptom.isBlank()) {
            throw new BizException(ErrorCode.BAD_REQUEST, "症状不能为空");
        }
        if (symptom.length() > SYMPTOM_MAX) {
            throw new BizException(ErrorCode.BAD_REQUEST, "症状最多 " + SYMPTOM_MAX + " 字");
        }

        // 一次查询同时供三处用：规则命中后的科室解析、模型提示词里的清单、
        // 缓存结论的合法性校验。三个地方认的是同一份清单，就不会出现
        // 「提示词里有这个科、校验时却查不到」这种自相矛盾。
        Map<String, Department> departments = enabledByCode();

        // ---------- 一、规则优先 ----------
        TriageRules.Match match = rules.match(symptom);
        if (match != null) {
            Department department = departments.get(match.departmentCode());
            if (department != null) {
                return new TriageOutcome(symptom, MatchedBy.RULE, false, department,
                        "命中关键词：" + String.join("、", match.matchedKeywords()),
                        doctors(department));
            }
            // 规则表引用了一个库里没有（或已停用）的科室。这不是「没命中」，是配置错了。
            // 但也不能因此把整个分诊打挂 —— 记一条 WARN 之后当作未命中继续往下走，
            // 抓这个错的是 CI 里的 TriageTop1IntegrationTest。
            log.warn("分诊规则表引用了库里不存在的科室 code={}（命中的词：{}），这条规则被跳过",
                    match.departmentCode(), match.matchedKeywords());
        }

        // ---------- 二、缓存（只缓存模型那条路的结论） ----------
        String cacheKey = RedisKeys.triageSymptom(Hashes.sha256Hex(TriageRules.normalize(symptom)));
        Optional<Cached> cached = readCache(cacheKey);
        if (cached.isPresent()) {
            Department department = departments.get(cached.get().code());
            if (department != null) {
                return new TriageOutcome(symptom, MatchedBy.LLM, true, department,
                        note("模型判断（缓存命中）", cached.get().reason()), doctors(department));
            }
            // 缓存里的科室已经停用或被删了。当作未命中 —— 下面会重新问一次模型，
            // 而不是把一条已经失效的推荐继续发给患者。
            log.debug("分诊缓存里的科室 code={} 已不可用，按未命中处理", cached.get().code());
        }

        // ---------- 三、模型兜底 ----------
        if (!llmClient.enabled()) {
            // 与 SemanticReviewer 同一个口径：按设计没跑 ≠ 调挂了。
            // 这里如实说「没有兜底」，而不是报错。
            return new TriageOutcome(symptom, MatchedBy.NONE, false, null,
                    "规则表没有覆盖这个症状，且 app.llm.enabled=false，没有模型兜底", List.of());
        }
        return askModel(symptom, departments, cacheKey);
    }

    private TriageOutcome askModel(String symptom, Map<String, Department> departments, String cacheKey) {
        try {
            JsonNode node = llmClient.chatJson(SYSTEM_PROMPT, userPrompt(symptom, departments.values()));
            String code = node.path("code").asText("").trim().toUpperCase(Locale.ROOT);
            String reason = truncate(node.path("reason").asText(""), REASON_MAX);

            Department department = departments.get(code);
            if (department == null) {
                // 模型编了一个库里没有的科室，或者答了空字符串（后者是提示词要求的「判不了」）。
                // 两种情况都判未命中 —— 名字里带「未命中」而不是替它猜一个科，
                // 因为一个猜出来的科室在界面上和一个真的推出来的长得一模一样。
                //
                // 这条结论**不写缓存**：把「没答上来」存 24 小时，等于让一次偶发失败
                // 变成持续 24 小时的失败，而期间重试是有意义的（换个采样可能就答对了）。
                return new TriageOutcome(symptom, MatchedBy.NONE, false, null,
                        code.isEmpty()
                                ? "模型判断信息不足，没有给出科室"
                                : "模型给的科室 '" + truncate(code, 20) + "' 不在科室清单里，已忽略",
                        List.of());
            }
            writeCache(cacheKey, code, reason);
            return new TriageOutcome(symptom, MatchedBy.LLM, false, department,
                    note("模型判断", reason), doctors(department));
        } catch (LlmUnavailableException ex) {
            // 不抛 503：分诊是推荐，推荐服务出问题时该说的是「这次没推荐出来」，
            // 而不是让患者连科室列表都拿不到。
            return new TriageOutcome(symptom, MatchedBy.NONE, false, null,
                    "规则表没有覆盖这个症状，模型这次也没答上来（" + ex.reason() + "）", List.of());
        }
    }

    /**
     * 组装用户提示词。
     *
     * <p>科室清单是**现查的**，不是写死在提示词里：写死之后新增一个科室就要记得回来改提示词，
     * 而漏改的表现是「模型永远推荐不到那个科」—— 它不会报错，只会一直少一个选项。
     *
     * <p>{@code symptom} 是患者输入，直接进了提示词，所以这里有提示词注入的面。
     * 之所以可以接受：最坏的结果是**他自己**看到一个错的科室推荐，而他本来就要自己选医生挂号 ——
     * 这个接口不改任何状态、不产生任何记录、也拿不到别人的数据。真正的护栏是返回值必须在
     * 库里查得到（见上面那段），它把「模型被带去说别的话」的影响限制在科室 code 这一栏上。
     */
    static String userPrompt(String symptom, Collection<Department> departments) {
        StringBuilder prompt = new StringBuilder(256);
        prompt.append("【科室清单】\n");
        for (Department department : departments) {
            prompt.append(department.getCode()).append(' ').append(department.getName()).append('\n');
        }
        prompt.append("【患者自述】\n").append(symptom.trim()).append('\n');
        return prompt.toString();
    }

    /**
     * 推荐这个科室下**窗口内还有号**的医生。
     *
     * <p>窗口是「今天起 {@code app.triage.doctor-window-days} 天」，与
     * {@code GET /api/schedules} 的 days 同一口径 —— 两个接口给出不同的可约范围，
     * 是那种「各自都对、合起来让人困惑」的不一致。
     *
     * <p>没有可用号源的医生**不出现在结果里**：推荐一个挂不上号的人，比不推荐更糟。
     * 科室整体没号时返回空列表，由前端显示「近期无号」。
     */
    private List<DoctorPick> doctors(Department department) {
        LocalDate today = LocalDate.now();
        List<Schedule> window = scheduleRepository.findByDepartmentIdAndWorkDateBetweenOrderByWorkDateAscPeriodAsc(
                department.getId(), today, today.plusDays(rules.doctorWindowDays() - 1L));

        Map<Long, List<Schedule>> bookable = new LinkedHashMap<>();
        for (Schedule schedule : window) {
            if (schedule.getStatus() != ScheduleStatus.OPEN
                    || schedule.getRemainingSlots() == null
                    || schedule.getRemainingSlots() <= 0) {
                continue;
            }
            bookable.computeIfAbsent(schedule.getDoctorId(), id -> new ArrayList<>()).add(schedule);
        }
        if (bookable.isEmpty()) {
            return List.of();
        }

        Map<Long, String> names = namesOf(bookable.keySet());
        List<DoctorPick> picks = new ArrayList<>(bookable.size());
        for (Map.Entry<Long, List<Schedule>> entry : bookable.entrySet()) {
            List<Schedule> mine = entry.getValue();
            // 取 min 而不是第一条：查询的 ORDER BY 确实保证了升序，但这里显式求最小值，
            // 就不用把这个函数的正确性挂在另一个方法的排序子句上。
            LocalDate earliest = mine.stream()
                    .map(Schedule::getWorkDate)
                    .min(LocalDate::compareTo)
                    .orElseThrow();
            int available = mine.stream().mapToInt(Schedule::getRemainingSlots).sum();
            picks.add(new DoctorPick(entry.getKey(), names.get(entry.getKey()), earliest, available));
        }
        // 按「最早能挂上的那天」升序，同日按医生 id —— 顺序必须稳定，否则同一个请求
        // 两次刷新可能给出不同的第一行，而那会被读成「推荐变了」。
        picks.sort(Comparator.comparing(DoctorPick::earliestDate).thenComparing(DoctorPick::doctorId));
        return picks;
    }

    /**
     * 医生姓名。{@code doctor_profile} 里**没有**姓名列，它在 {@code sys_user.real_name}，
     * 而 {@code schedule.doctor_id} 的语义正是 {@code sys_user.id}（见 V3 迁移开头的说明）。
     * 两处 id 空间一致，所以这里能直接按 id 查名字 —— 这不是巧合，是那条约定换来的。
     *
     * <p>查不到就返回没有这一项，调用方拿到的 realName 是 null。名字缺失是数据损坏，
     * 不该让整个推荐失败；前端的兜底是显示 {@code 医生 #id}，与挂号页现在的表现一致。
     */
    private Map<Long, String> namesOf(Collection<Long> doctorIds) {
        Map<Long, String> names = new HashMap<>();
        for (SysUser user : sysUserRepository.findAllById(doctorIds)) {
            names.put(user.getId(), user.getRealName());
        }
        return names;
    }

    /** 只回启用中的科室，按 id 升序 —— 与 {@code GET /api/departments} 同一份清单、同一个顺序。 */
    private Map<String, Department> enabledByCode() {
        Map<String, Department> byCode = new LinkedHashMap<>();
        for (Department department : departmentRepository.findByEnabledTrueOrderByIdAsc()) {
            byCode.put(department.getCode().toUpperCase(Locale.ROOT), department);
        }
        return byCode;
    }

    /**
     * 读缓存。**任何异常都当作未命中**：缓存坏了只该让这次多花一次模型调用，
     * 不该让分诊失败 —— 这与 {@code SlotStockService} 里「Redis 挂了走 DB 兜底」是同一个思路，
     * 区别只是这里的兜底是「重新问一次模型」。
     */
    private Optional<Cached> readCache(String key) {
        try {
            String raw = redis.opsForValue().get(key);
            if (raw == null || raw.isBlank()) {
                return Optional.empty();
            }
            JsonNode node = MAPPER.readTree(raw);
            String code = node.path("code").asText("").trim().toUpperCase(Locale.ROOT);
            if (code.isEmpty()) {
                return Optional.empty();
            }
            return Optional.of(new Cached(code, node.path("reason").asText("")));
        } catch (RuntimeException | JsonProcessingException ex) {
            log.warn("分诊缓存读取失败，按未命中处理：{}", ex.getMessage());
            return Optional.empty();
        }
    }

    /**
     * 写缓存。失败只记一条 WARN —— 结论已经在返回值里了，缓存写不进去不会让它变错。
     *
     * <p>存的键是症状哈希、值是 {@code {"code":...,"reason":...}}。存 code 而不是
     * department id 是刻意的：id 由自增分配，同一个 code 在不同库里可以是不同的 id
     * （{@code DepartmentService} 的类注释专门写了这件事），而缓存的 TTL 是 24 小时 ——
     * 足够把一个库里的 id 带到另一个库里去。
     */
    private void writeCache(String key, String code, String reason) {
        try {
            Map<String, String> payload = new LinkedHashMap<>();
            payload.put("code", code);
            payload.put("reason", reason);
            redis.opsForValue().set(key, MAPPER.writeValueAsString(payload), rules.cacheTtl());
        } catch (RuntimeException | JsonProcessingException ex) {
            log.warn("分诊缓存写入失败（不影响本次结论）：{}", ex.getMessage());
        }
    }

    private static String note(String prefix, String reason) {
        return reason == null || reason.isBlank() ? prefix : prefix + "：" + reason;
    }

    private static String truncate(String text, int max) {
        if (text == null) {
            return "";
        }
        return text.length() <= max ? text : text.substring(0, max) + "...";
    }

    /** 缓存里的一条模型结论。 */
    private record Cached(String code, String reason) {
    }
}
