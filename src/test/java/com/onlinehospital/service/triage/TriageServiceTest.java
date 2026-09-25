package com.onlinehospital.service.triage;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.onlinehospital.ai.LlmClient;
import com.onlinehospital.ai.LlmUnavailableException;
import com.onlinehospital.common.BizException;
import com.onlinehospital.common.ErrorCode;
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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Duration;
import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 分诊的三级流水线。这个测试类要钉住的是**每一级各自在什么条件下被走到**：
 *
 * <ol>
 *   <li><b>规则命中时一次模型都不调</b> —— 这是整个设计存在的理由。规则表是免费的、
 *       模型是收费的，如果命中规则之后还去问一次模型，那这个三级结构就只剩装饰。</li>
 *   <li><b>缓存命中也一次模型都不调</b> —— 「热症状零 LLM」这句话唯一可被检验的含义。</li>
 *   <li><b>模型给的科室必须能在库里查到</b> —— 编一个不存在的 code 时判未命中，
 *       而不是把它透给前端。一个猜出来的科室在界面上和一个真推出来的长得一模一样。</li>
 *   <li><b>任何失败都答「没匹配到」，不答 5xx</b> —— 分诊只是推荐，
 *       推荐服务出问题不该让患者连科室列表都看不到。</li>
 * </ol>
 */
@ExtendWith(MockitoExtension.class)
class TriageServiceTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final LocalDate TODAY = LocalDate.now();

    @Mock
    private DepartmentRepository departmentRepository;
    @Mock
    private ScheduleRepository scheduleRepository;
    @Mock
    private SysUserRepository sysUserRepository;
    @Mock
    private LlmClient llmClient;
    @Mock
    private StringRedisTemplate redis;
    @Mock
    private ValueOperations<String, String> valueOps;

    private TriageRules rules;
    private TriageService service;

    @BeforeEach
    void setUp() {
        rules = new TriageRules(List.of(
                new TriageRules.Rule("CARDIO", List.of("胸闷", "心悸")),
                new TriageRules.Rule("RESP", List.of("咳嗽"))), 24, 7);

        lenient().when(redis.opsForValue()).thenReturn(valueOps);
        lenient().when(departmentRepository.findByEnabledTrueOrderByIdAsc())
                .thenReturn(List.of(department(1L, "CARDIO", "心血管内科"), department(2L, "RESP", "呼吸内科")));
        lenient().when(scheduleRepository.findByDepartmentIdAndWorkDateBetweenOrderByWorkDateAscPeriodAsc(
                any(), any(), any())).thenReturn(List.of());

        service = new TriageService(rules, departmentRepository, scheduleRepository, sysUserRepository,
                llmClient, redis);
    }

    // ---------- 一、规则优先 ----------

    @Test
    @DisplayName("规则命中：结论来自规则表，**一次模型调用都没有**，也不碰 Redis")
    void aRuleHitNeverTouchesTheModelOrTheCache() {
        TriageOutcome outcome = service.suggest("胸闷心悸两天了");

        assertThat(outcome.matchedBy()).isEqualTo(MatchedBy.RULE);
        assertThat(outcome.cached()).isFalse();
        assertThat(outcome.department().getCode()).isEqualTo("CARDIO");
        assertThat(outcome.note()).as("命中的词要摆出来，结论才可复核").contains("胸闷", "心悸");

        // 这一条是整个三级结构存在的理由。它红了就说明规则表变成了装饰
        verifyNoInteractions(llmClient);
        verifyNoInteractions(redis);
    }

    @Test
    @DisplayName("规则表引用了库里没有的科室：跳过它、记 WARN，**不影响其余路径**")
    void aRulePointingAtANonexistentDepartmentFallsThrough() {
        // 只有 RESP 在库里，规则表却把「胸闷」指向 CARDIO
        when(departmentRepository.findByEnabledTrueOrderByIdAsc())
                .thenReturn(List.of(department(2L, "RESP", "呼吸内科")));
        when(llmClient.enabled()).thenReturn(false);

        TriageOutcome outcome = service.suggest("胸闷");

        // 不是「命中了一个不存在的科室」，而是「没命中，往下走」
        assertThat(outcome.matchedBy()).isEqualTo(MatchedBy.NONE);
        assertThat(outcome.department()).isNull();
    }

    // ---------- 二、缓存 ----------

    @Test
    @DisplayName("缓存命中：cached=true、真正的那次模型调用是零 —— 「热症状零 LLM」的可检验含义")
    void aCacheHitAsksTheModelNothing() throws Exception {
        when(valueOps.get(anyString())).thenReturn(
                MAPPER.writeValueAsString(java.util.Map.of("code", "RESP", "reason", "考虑呼吸道感染")));

        TriageOutcome outcome = service.suggest("嗓子不太舒服");

        assertThat(outcome.matchedBy()).isEqualTo(MatchedBy.LLM);
        assertThat(outcome.cached()).isTrue();
        assertThat(outcome.department().getCode()).isEqualTo("RESP");
        assertThat(outcome.note()).contains("缓存命中", "考虑呼吸道感染");

        // 连 enabled() 都不该问 —— 缓存命中时整条模型路径一次都不走
        verifyNoInteractions(llmClient);
    }

    @Test
    @DisplayName("缓存键按归一化后的症状算：标点与空白的差别不该产生第二条缓存")
    void theCacheKeyIgnoresPunctuationAndCase() {
        when(llmClient.enabled()).thenReturn(false);
        when(valueOps.get(anyString())).thenReturn(null);

        // 这两个症状必须都不命中规则表，否则会在第一级就返回、根本走不到缓存
        service.suggest("肚子、不太舒服！");
        service.suggest(" 肚子不太舒服 ");

        ArgumentCaptor<String> keys = ArgumentCaptor.forClass(String.class);
        verify(valueOps, org.mockito.Mockito.times(2)).get(keys.capture());

        assertThat(keys.getAllValues().get(0))
                .as("归一化必须与匹配用的是同一个函数 —— 两边各写一套会让缓存命中率莫名地低")
                .isEqualTo(keys.getAllValues().get(1));
        assertThat(keys.getAllValues().get(0))
                .isEqualTo(RedisKeys.triageSymptom(com.onlinehospital.common.Hashes.sha256Hex("肚子不太舒服")));
    }

    @Test
    @DisplayName("缓存里的科室已停用：当作未命中重新问模型，而不是把一条失效的推荐发出去")
    void aCacheEntryPointingAtADisabledDepartmentIsIgnored() throws Exception {
        when(llmClient.enabled()).thenReturn(true);
        when(valueOps.get(anyString())).thenReturn(
                MAPPER.writeValueAsString(java.util.Map.of("code", "GASTRO", "reason", "旧的结论")));
        when(llmClient.chatJson(anyString(), anyString())).thenReturn(json("{\"code\":\"RESP\",\"reason\":\"重新判断\"}"));

        TriageOutcome outcome = service.suggest("说不清哪里不舒服");

        assertThat(outcome.cached()).as("这条结论是新问出来的，不是缓存里的").isFalse();
        assertThat(outcome.department().getCode()).isEqualTo("RESP");
    }

    @Test
    @DisplayName("缓存读坏了按未命中处理：缓存出问题只该多花一次模型调用，不该让分诊失败")
    void aCorruptCacheEntryIsTreatedAsAMiss() {
        when(llmClient.enabled()).thenReturn(false);
        when(valueOps.get(anyString())).thenReturn("{ 这不是 JSON");

        TriageOutcome outcome = service.suggest("说不清哪里不舒服");

        assertThat(outcome.matchedBy()).isEqualTo(MatchedBy.NONE);
    }

    // ---------- 三、模型兜底 ----------

    @Test
    @DisplayName("模型兜底：结论带上模型给的理由，并且写进缓存")
    void aModelAnswerIsCached() throws Exception {
        when(llmClient.enabled()).thenReturn(true);
        when(valueOps.get(anyString())).thenReturn(null);
        when(llmClient.chatJson(anyString(), anyString()))
                .thenReturn(json("{\"code\":\"resp\",\"reason\":\"考虑呼吸道感染\"}"));

        TriageOutcome outcome = service.suggest("嗓子不太舒服");

        assertThat(outcome.matchedBy()).isEqualTo(MatchedBy.LLM);
        assertThat(outcome.cached()).isFalse();
        assertThat(outcome.department().getCode())
                .as("模型返回小写 code 也要认得 —— 归一化在服务层做，不指望模型守格式")
                .isEqualTo("RESP");

        ArgumentCaptor<String> payload = ArgumentCaptor.forClass(String.class);
        verify(valueOps).set(anyString(), payload.capture(), eq(Duration.ofHours(24)));
        assertThat(payload.getValue()).contains("RESP").contains("考虑呼吸道感染");
    }

    @Test
    @DisplayName("模型编了一个库里没有的科室：判未命中，**并且不写缓存**")
    void anInventedDepartmentIsRejectedAndNotCached() throws Exception {
        when(llmClient.enabled()).thenReturn(true);
        when(valueOps.get(anyString())).thenReturn(null);
        when(llmClient.chatJson(anyString(), anyString()))
                .thenReturn(json("{\"code\":\"NEUROLOGY\",\"reason\":\"建议看神经内科\"}"));

        TriageOutcome outcome = service.suggest("说不清哪里不舒服");

        assertThat(outcome.matchedBy()).isEqualTo(MatchedBy.NONE);
        assertThat(outcome.department()).isNull();
        assertThat(outcome.note()).as("编出来的 code 不许透给前端，但可以出现在日志/说明里").contains("NEUROLOGY");
        verify(valueOps, never()).set(anyString(), anyString(), any(Duration.class));
    }

    @Test
    @DisplayName("模型答空 code（提示词要求它在判不了时这么答）：判未命中，也不写缓存")
    void anEmptyAnswerIsAMissAndIsNotCached() throws Exception {
        when(llmClient.enabled()).thenReturn(true);
        when(valueOps.get(anyString())).thenReturn(null);
        when(llmClient.chatJson(anyString(), anyString()))
                .thenReturn(json("{\"code\":\"\",\"reason\":\"信息不足\"}"));

        TriageOutcome outcome = service.suggest("说不清哪里不舒服");

        assertThat(outcome.matchedBy()).isEqualTo(MatchedBy.NONE);
        assertThat(outcome.note()).contains("信息不足");
        verify(valueOps, never())
                .set(anyString(), anyString(), any(Duration.class));
    }

    @Test
    @DisplayName("模型调不通：答「没匹配到」，**不抛 503** —— 分诊只是推荐，挂了不该挡住挂号")
    void aModelFailureBecomesAMissNotAnError() {
        when(llmClient.enabled()).thenReturn(true);
        when(valueOps.get(anyString())).thenReturn(null);
        when(llmClient.chatJson(anyString(), anyString()))
                .thenThrow(new LlmUnavailableException(LlmUnavailableException.Reason.TIMEOUT, "超时"));

        TriageOutcome outcome = service.suggest("说不清哪里不舒服");

        assertThat(outcome.matchedBy()).isEqualTo(MatchedBy.NONE);
        assertThat(outcome.note()).contains("TIMEOUT");
    }

    @Test
    @DisplayName("app.llm.enabled=false：不调模型、不报错，说明里点出没有兜底")
    void aDisabledModelIsHonestAboutThereBeingNoFallback() {
        when(llmClient.enabled()).thenReturn(false);
        when(valueOps.get(anyString())).thenReturn(null);

        TriageOutcome outcome = service.suggest("说不清哪里不舒服");

        assertThat(outcome.matchedBy()).isEqualTo(MatchedBy.NONE);
        assertThat(outcome.note()).contains("没有模型兜底");
        verify(llmClient, never()).chatJson(anyString(), anyString());
    }

    @Test
    @DisplayName("提示词里的科室清单是**现查的** —— 写死的话新增科室永远推不到，而且不会报错")
    void thePromptUsesTheLiveDepartmentList() throws Exception {
        when(llmClient.enabled()).thenReturn(true);
        when(valueOps.get(anyString())).thenReturn(null);
        when(llmClient.chatJson(anyString(), anyString())).thenReturn(json("{\"code\":\"\",\"reason\":\"\"}"));

        service.suggest("说不清哪里不舒服");

        ArgumentCaptor<String> prompt = ArgumentCaptor.forClass(String.class);
        verify(llmClient).chatJson(anyString(), prompt.capture());
        assertThat(prompt.getValue()).contains("CARDIO 心血管内科").contains("RESP 呼吸内科")
                .contains("说不清哪里不舒服");
    }

    // ---------- 输入校验 ----------

    @Test
    @DisplayName("症状为空或超长：400，且不查库、不调模型")
    void blankOrOverlongSymptomsAreRejected() {
        assertThatThrownBy(() -> service.suggest("  "))
                .isInstanceOf(BizException.class)
                .satisfies(ex -> assertThat(((BizException) ex).errorCode()).isEqualTo(ErrorCode.BAD_REQUEST));
        assertThatThrownBy(() -> service.suggest("胸".repeat(201)))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("200");

        verifyNoInteractions(departmentRepository, llmClient, redis);
    }

    // ---------- 医生推荐 ----------

    @Test
    @DisplayName("医生推荐：只收 OPEN 且有余量的号，按医生汇总，最早日期取 min，余量取和")
    void onlyBookableSlotsAreRecommended() {
        when(scheduleRepository.findByDepartmentIdAndWorkDateBetweenOrderByWorkDateAscPeriodAsc(
                eq(1L), eq(TODAY), eq(TODAY.plusDays(6))))
                .thenReturn(List.of(
                        schedule(11L, TODAY.plusDays(2), 3, ScheduleStatus.OPEN),
                        schedule(11L, TODAY.plusDays(1), 2, ScheduleStatus.OPEN),
                        schedule(12L, TODAY.plusDays(3), 5, ScheduleStatus.OPEN),
                        schedule(13L, TODAY.plusDays(1), 5, ScheduleStatus.CLOSED),
                        schedule(14L, TODAY.plusDays(1), 0, ScheduleStatus.OPEN)));
        when(sysUserRepository.findAllById(any())).thenReturn(List.of(
                user(11L, "张主任"), user(12L, "李医生")));

        TriageOutcome outcome = service.suggest("胸闷");

        assertThat(outcome.doctors()).extracting(DoctorPick::doctorId)
                .as("停诊的 13 与没号的 14 都不该出现 —— 推荐一个挂不上号的人比不推荐更糟")
                .containsExactly(11L, 12L);
        DoctorPick first = outcome.doctors().get(0);
        assertThat(first.realName()).isEqualTo("张主任");
        assertThat(first.earliestDate()).isEqualTo(TODAY.plusDays(1));
        assertThat(first.availableSlots()).as("是窗口内合计，不是某一天").isEqualTo(5);
    }

    @Test
    @DisplayName("医生没有一条可约号时整列返回空 —— 由前端显示「近期无号」，不是错误")
    void noBookableSlotsYieldsAnEmptyList() {
        TriageOutcome outcome = service.suggest("胸闷");

        assertThat(outcome.doctors()).isEmpty();
        assertThat(outcome.department()).isNotNull();
        verify(sysUserRepository, never()).findAllById(any());
    }

    @Test
    @DisplayName("姓名查不到时 realName 为 null，整条推荐不受影响 —— 数据损坏不该让分诊失败")
    void aMissingDoctorNameDoesNotBreakTheRecommendation() {
        when(scheduleRepository.findByDepartmentIdAndWorkDateBetweenOrderByWorkDateAscPeriodAsc(
                any(), any(), any()))
                .thenReturn(List.of(schedule(11L, TODAY.plusDays(1), 3, ScheduleStatus.OPEN)));
        when(sysUserRepository.findAllById(any())).thenReturn(List.of());

        TriageOutcome outcome = service.suggest("胸闷");

        assertThat(outcome.doctors()).hasSize(1);
        assertThat(outcome.doctors().get(0).realName()).isNull();
    }

    // ---------- 构造替身 ----------

    private static Department department(Long id, String code, String name) {
        Department department = new Department();
        department.setId(id);
        department.setCode(code);
        department.setName(name);
        department.setEnabled(true);
        return department;
    }

    private static Schedule schedule(Long doctorId, LocalDate date, int remaining, ScheduleStatus status) {
        Schedule schedule = new Schedule();
        schedule.setDoctorId(doctorId);
        schedule.setDepartmentId(1L);
        schedule.setWorkDate(date);
        schedule.setPeriod("AM");
        schedule.setTotalSlots(10);
        schedule.setRemainingSlots(remaining);
        schedule.setStatus(status);
        return schedule;
    }

    private static SysUser user(Long id, String realName) {
        SysUser user = new SysUser();
        user.setId(id);
        user.setRealName(realName);
        return user;
    }

    private static JsonNode json(String raw) throws Exception {
        return MAPPER.readTree(raw);
    }
}
