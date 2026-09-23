package com.onlinehospital.repository;

import com.onlinehospital.domain.entity.PrescriptionOcr;
import com.onlinehospital.domain.enums.OcrStatus;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface PrescriptionOcrRepository extends JpaRepository<PrescriptionOcr, Long> {

    /**
     * 同一张图（sha256 相同）已经成功识别过就直接复用结果。
     * 取成功的那条 —— 失败记录留着不影响复用，但绝不能拿它当结果返回。
     *
     * <b>范围限在同一患者内，是刻意的。</b> 缓存要解决的问题是「同一个人重复上传同一张图」
     * （手抖点了两次、网络重试），而这个问题在患者维度内就被完全覆盖了。做成全局命中则会
     * 多暴露一件事：B 患者上传某张图时若能命中 A 的记录，就等于告诉他「这张图有人传过」——
     * 而处方照片的相似性本身就是关于那个人的信息（同一家医院的模板方尤其明显）。
     * 少一个跨患者的复用，换掉一条信息泄露路径。
     */
    Optional<PrescriptionOcr> findFirstByPatientIdAndImageSha256AndStatusOrderByIdDesc(
            Long patientId, String imageSha256, OcrStatus status);

    /**
     * 某位患者的识别历史，新的在前。
     *
     * <b>并列时按 id 兜底是必要的，不是顺手写的。</b> {@code created_at} 是 DATETIME(3)，
     * 而「同一毫秒落两行」在这里真会发生 —— 模型连不上时（没有 key、网关 5xx）
     * 一次识别几毫秒就结束，两次失败之间根本不到一毫秒。没兜底时并列行的顺序交给存储引擎，
     * 同一份数据两次查询可能给出不同顺序，而「最近一次是哪条失败了」正是排障时要看的那一眼。
     */
    List<PrescriptionOcr> findByPatientIdOrderByCreatedAtDescIdDesc(Long patientId);
}
