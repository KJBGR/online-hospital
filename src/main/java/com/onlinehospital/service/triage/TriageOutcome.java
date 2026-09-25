package com.onlinehospital.service.triage;

import com.onlinehospital.domain.entity.Department;

import java.time.LocalDate;
import java.util.List;

/**
 * 一次分诊的结论。服务层的返回类型，由 {@code TriageController} 映成对外的 view。
 *
 * <p><b>{@code matchedBy} 是这份结论里最重要的一栏</b>，比推荐了哪个科还重要：
 * 它区分了「查表查到的」「模型判断的」「压根没判断出来」三种情况。少了它，
 * 前端就只能显示一个科室名 —— 而患者没有理由知道该不该信它，
 * 排障的人也无从判断模型到底跑没跑（这正是「缓存命中零模型调用」这句话要能被验证的地方）。
 */
public record TriageOutcome(String symptom,
                            MatchedBy matchedBy,
                            boolean cached,
                            Department department,
                            String note,
                            List<DoctorPick> doctors) {

    public enum MatchedBy {
        /** 命中规则表。零模型调用 —— 这是绝大多数请求该走的路径。 */
        RULE,
        /** 规则表没覆盖，模型给出的结论。可能是本次调用的，也可能是缓存里的（看 {@code cached}）。 */
        LLM,
        /** 没能给出结论：规则表没覆盖，且模型关着、没答上来、或答了一个库里不存在的科室。 */
        NONE
    }

    /**
     * 一位可推荐的医生。
     *
     * <p>{@code earliestDate} 是他**窗口内最早有号的那天**，{@code availableSlots} 是
     * 窗口内可约余量的**合计**（不是某一天的余量）。两个数回答的是不同的问题：
     * 前者是「我最快什么时候能看上」，后者是「我还来不来得及」。
     *
     * <p>{@code realName} 取自 {@code sys_user.real_name}。这是全仓**唯一**把医生姓名
     * 送到客户端的地方 —— 别处（挂号页、排班列表）只有 {@code 医生 #12}。
     * 没有顺手把那几个接口也改了，是因为它们的响应体各有 HTTP 断言钉着字段，
     * 而分诊页是新的、没有历史包袱。
     */
    public record DoctorPick(Long doctorId, String realName, LocalDate earliestDate, int availableSlots) {
    }
}
