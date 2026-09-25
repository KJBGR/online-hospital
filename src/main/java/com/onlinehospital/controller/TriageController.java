package com.onlinehospital.controller;

import com.onlinehospital.common.Result;
import com.onlinehospital.domain.entity.Department;
import com.onlinehospital.security.RequireRole;
import com.onlinehospital.service.triage.TriageOutcome;
import com.onlinehospital.service.triage.TriageService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.List;

/**
 * 分诊：症状 → 科室 → 可约医生。
 *
 * <p>权限是「已登录即可」，与 {@code GET /api/departments}、{@code GET /api/schedules} 一致：
 * 它只是把科室与号源按症状重新组织了一遍，读的还是那两份公开数据。
 * 挂到 PATIENT 上看着更严，但医生与管理员也需要同一个入口 ——
 * 而「更严」在这里并不换来任何保护。
 *
 * <p><b>它是只读的。</b>不创建问诊、不改挂号状态、不写任何表：分诊只是推荐，
 * 患者仍然要自己在挂号页选定医生。所以这个接口返回的「没匹配到」是正常反馈，
 * 不是错误 —— 客户端不该因为分诊没结论就挡住挂号入口。
 *
 * <p>用 GET 而不是 POST：语义上它是一次查询，症状是查询条件。代价是症状长度受 URL 限制，
 * 所以服务层把自述卡在 200 字（分诊要的是「胸闷心慌两天」这种短语，不是完整病历）。
 */
@RestController
@RequestMapping("/api/triage")
public class TriageController {

    private final TriageService triageService;

    public TriageController(TriageService triageService) {
        this.triageService = triageService;
    }

    /** 与 {@code DepartmentController.DepartmentView} 同形，但各自声明 —— 本仓库每个控制器都自带 view。 */
    public record DepartmentView(Long id, String code, String name) {

        static DepartmentView of(Department department) {
            return new DepartmentView(department.getId(), department.getCode(), department.getName());
        }
    }

    /**
     * 一位可推荐医生。
     *
     * <p>{@code realName} 可能为 {@code null}（医生档案与账号对不上时）。客户端要按
     * 挂号页现在的样子兜底显示成 {@code 医生 #id}，而不是让这一行空着。
     *
     * <p>{@code availableSlots} 是**窗口内可约余量的合计**，不是某一天的余量 ——
     * 与 {@code earliestDate}（最早有号的那天）回答的是两个不同的问题。
     */
    public record DoctorPick(Long doctorId, String realName, LocalDate earliestDate, int availableSlots) {

        static DoctorPick of(TriageOutcome.DoctorPick pick) {
            return new DoctorPick(pick.doctorId(), pick.realName(), pick.earliestDate(), pick.availableSlots());
        }
    }

    /**
     * 一次分诊的结论。
     *
     * <p>{@code matchedBy} 取值 {@code RULE / LLM / NONE}，{@code cached} 只在
     * {@code matchedBy=LLM} 时有意义（规则命中的结果不进缓存）。两个字段都送到客户端，
     * 因为它们回答了「这个结论该不该信」：命中规则表是人写死的、模型判断的要看模型在不在。
     *
     * <p>{@code note} 是可以直接展示给患者的解释，三种取值各有一套：
     * 规则命中时是命中的关键词，模型判断时是模型给的理由，没匹配到时是没匹配到的原因。
     */
    public record TriageSuggestion(String symptom,
                                   String matchedBy,
                                   boolean cached,
                                   DepartmentView department,
                                   String note,
                                   List<DoctorPick> doctors) {

        static TriageSuggestion of(TriageOutcome outcome) {
            return new TriageSuggestion(outcome.symptom(),
                    outcome.matchedBy().name(),
                    outcome.cached(),
                    outcome.department() == null ? null : DepartmentView.of(outcome.department()),
                    outcome.note(),
                    outcome.doctors().stream().map(DoctorPick::of).toList());
        }
    }

    @GetMapping("/suggestion")
    @RequireRole
    public Result<TriageSuggestion> suggest(@RequestParam String symptom) {
        return Result.ok(TriageSuggestion.of(triageService.suggest(symptom)));
    }
}
