package com.onlinehospital.service.review;

import com.onlinehospital.domain.entity.Drug;
import com.onlinehospital.domain.entity.Prescription;
import com.onlinehospital.domain.entity.PrescriptionItem;

import java.util.List;
import java.util.Map;

/**
 * 各维度共享的只读输入。
 *
 * 药品按 id 收成 Map 而不是 List：各维度都要「按 drugId 取药」，
 * 各自 findByCode / 线性扫描会把同一批数据查三遍，而且几份结果之间
 * 可能读到不同快照 —— 并行跑的时候这个窗口是真实存在的。
 *
 * 记录本身就是「快照」这个语义：语义维度把它拼成提示词发出去，之后即使
 * 处方被改，发出去的那份内容也回不来了 —— 明细里留存的模型原话，对应的就是这份快照。
 *
 * @param chiefComplaint 主诉。适应症维度拿它跟药品禁忌关键词比，语义维度也读它。
 *                       目前唯一的临床文本来源；接上诊断字段后这里换成诊断。
 */
public record ReviewContext(Prescription prescription,
                            List<PrescriptionItem> items,
                            Map<Long, Drug> drugs,
                            String chiefComplaint) {

    /** 处方里的药品 id 集合，相互作用维度查图用。 */
    public List<Long> drugIds() {
        return items.stream().map(PrescriptionItem::getDrugId).distinct().toList();
    }

    public String drugName(Long drugId) {
        Drug drug = drugs.get(drugId);
        return drug == null ? ("#" + drugId) : drug.getName();
    }
}
