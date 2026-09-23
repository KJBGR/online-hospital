package com.onlinehospital.job;

import com.onlinehospital.domain.entity.Consultation;
import com.onlinehospital.repository.ConsultationRepository;
import com.onlinehospital.service.consultation.ConsultationTransitionService;
import com.xxl.job.core.context.XxlJobHelper;
import com.xxl.job.core.handler.annotation.XxlJob;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 问诊投影对账。
 *
 * 存在意义：{@code consultation} 表里的 status 只是事件流的一次投影，
 * 而「事件是真相源」这句话**没人验证就只是一句说法**。这个任务定期把两者比一遍，
 * 不一致就报错 —— 它不自动修复，因为不一致有两种可能的成因
 * （投影被绕过事件直接改了 / 事件丢了），修复方向完全相反，自动修会把错误的那一种固化下来。
 *
 * 两种触发方式，靠任务参数区分：
 *   - 留空：抽样最近 50 条问诊
 *   - 填一个问诊 id：只查这一条（排查具体问题时用）
 */
@Component
public class ConsultationAuditJob {

    private static final Logger log = LoggerFactory.getLogger(ConsultationAuditJob.class);

    private final ConsultationRepository consultationRepository;
    private final ConsultationTransitionService transitionService;

    public ConsultationAuditJob(ConsultationRepository consultationRepository,
                                ConsultationTransitionService transitionService) {
        this.consultationRepository = consultationRepository;
        this.transitionService = transitionService;
    }

    @XxlJob("consultationProjectionAuditHandler")
    public void auditProjection() {
        try {
            List<Long> ids = resolveTargetIds(XxlJobHelper.getJobParam());
            List<Long> inconsistent = new ArrayList<>();

            for (Long id : ids) {
                ConsultationTransitionService.ProjectionCheck check = transitionService.verifyProjection(id);
                if (!check.consistent()) {
                    inconsistent.add(id);
                    log.error("对账不一致 consultationId={} {}", id, check.reason());
                    XxlJobHelper.log("不一致 consultationId={} {}", id, check.reason());
                }
            }

            String summary = String.format("对账 检查=%d 一致=%d 不一致=%d",
                    ids.size(), ids.size() - inconsistent.size(), inconsistent.size());
            XxlJobHelper.log(summary);

            if (inconsistent.isEmpty()) {
                XxlJobHelper.handleSuccess(summary);
            } else {
                // 不一致必须上报成失败。报成功的话这个任务就退化成「每天跑一次、每天绿」，
                // 而它存在的全部意义就在于不一致时能被看见。
                XxlJobHelper.handleFail(summary + "，问题问诊：" + inconsistent);
            }
        } catch (Exception ex) {
            log.error("问诊对账任务异常", ex);
            XxlJobHelper.log("问诊对账任务异常: {}", ex.getMessage());
            XxlJobHelper.handleFail(ex.getMessage());
        }
    }

    /** 参数是一个问诊 id 就只查它；否则抽样最近 50 条。 */
    private List<Long> resolveTargetIds(String jobParam) {
        if (jobParam != null && !jobParam.isBlank()) {
            try {
                return List.of(Long.parseLong(jobParam.trim()));
            } catch (NumberFormatException ex) {
                // 参数写错了就抛，不要静默退化成抽样 —— 那样看起来「跑过了」，
                // 实际查的是另一批数据，排查时会被误导。
                throw new IllegalArgumentException("任务参数应为问诊 id，实际收到: " + jobParam, ex);
            }
        }
        return consultationRepository.findTop50ByOrderByIdDesc()
                .stream()
                .map(Consultation::getId)
                .toList();
    }
}
