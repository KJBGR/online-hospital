<script setup lang="ts">
/**
 * 审方结论面板。医生开方页与药师详情页共用。
 *
 * 这个组件存在的主要理由是**如实呈现**，有三处刻意没有「美化」：
 *
 * 1. 四个维度按 dimension 取，**不按下标** —— 后端那条集成测试断言用的是
 *    `containsExactlyInAnyOrder`，顺序没有承诺。
 * 2. `SKIPPED` 与 `ERROR` 各自显示成「未运行」「执行失败」，**都不是绿色**。
 *    它们不代表通过，也不代表不通过，是「这一维没有出结论」的两种不同来历。
 * 3. 整体状态照实显示。默认配置（LLM 关）下语义维是 SKIPPED，而 SKIPPED
 *    对聚合结论没有任何影响 —— 一张干净处方就是 **已通过**。这里不会因为
 *    「有一维没跑」就把它写成「转人工」：那是后端特意没有做的静默降级。
 */
import { computed } from 'vue'
import { DIMENSION, PRESCRIPTION_STATUS, RISK_LEVEL, VERDICT, labelOf } from '@/utils/labels'
import type { DimensionView, ReviewDimension, ReviewView } from '@/types/api'

const props = defineProps<{ review: ReviewView }>()

/** 展示顺序固定，与后端返回顺序无关。 */
const ORDER: ReviewDimension[] = ['INTERACTION', 'DOSAGE', 'INDICATION', 'SEMANTIC']

const dimensions = computed(() =>
  ORDER.map((name) => props.review.dimensions.find((item) => item.dimension === name)).filter(
    (item): item is DimensionView => item !== undefined,
  ),
)

const semanticSkipped = computed(
  () => dimensions.value.find((item) => item.dimension === 'SEMANTIC')?.verdict === 'SKIPPED',
)

function text(value: unknown): string {
  if (value === null || value === undefined || value === '') return '-'
  return String(value)
}

/**
 * 每个维度的 detail 结构都不一样，只能分别渲染 —— 这也是为什么要传 dimension 进来。
 * 返回一句话而不是让模板拼字段，是为了让「哪个键属于哪个维度」只写在代码里一次。
 */
function describe(dimension: ReviewDimension, entry: Record<string, unknown>): string {
  switch (dimension) {
    case 'INTERACTION': {
      if (entry.note) return text(entry.note)
      const drugs = `${text(entry.fromDrugName)} → ${text(entry.toDrugName)}`
      const prefix = entry.direct === true ? drugs : `传递路径（深度 ${text(entry.depth)}）：${drugs}`
      const suffix = [text(entry.severity), text(entry.mechanism)].filter((part) => part !== '-')
      return suffix.length > 0 ? `${prefix}｜${suffix.join('｜')}` : prefix
    }
    case 'DOSAGE': {
      if (entry.note) return text(entry.note)
      const base = `${text(entry.drugName)}：日剂量 ${text(entry.dailyDose)}，上限 ${text(entry.maxDailyDose)}`
      return entry.ratio === undefined ? base : `${base}（占上限 ${text(entry.ratio)}）`
    }
    case 'INDICATION': {
      if (entry.note) return text(entry.note)
      return `${text(entry.drugName)}｜命中「${text(entry.keyword)}」｜主诉「${text(entry.complaint)}」`
    }
    case 'SEMANTIC': {
      // 下面这两个键来自 failed() / skipped() 两条静态构造：它们没有 verdict 可展示，只有原因
      if (entry.skipped) return `未运行：${text(entry.skipped)}`
      if (entry.error) return `执行失败：${text(entry.error)}`
      return `${text(entry.verdict)}（模型 ${text(entry.model)}）：${text(entry.reason)}`
    }
  }
  // 后端将来加了新维度时兜底：宁可显示原始 JSON，也不要显示一片空白
  return JSON.stringify(entry)
}
</script>

<template>
  <div>
    <div class="summary">
      <el-tag :type="labelOf(PRESCRIPTION_STATUS, review.status).type">
        {{ labelOf(PRESCRIPTION_STATUS, review.status).label }}
      </el-tag>
      <el-tag v-if="review.riskLevel" :type="labelOf(RISK_LEVEL, review.riskLevel).type">
        综合风险：{{ labelOf(RISK_LEVEL, review.riskLevel).label }}
      </el-tag>
      <span class="muted">审方总耗时 {{ review.totalLatencyMs }} ms</span>
      <span v-if="review.statusChanged" class="muted">· 状态已变更</span>
    </div>

    <p class="summary-text">{{ review.summary }}</p>

    <el-alert
      v-if="semanticSkipped"
      class="card-gap"
      type="info"
      :closable="false"
      show-icon
      title="语义审方未启用，这一维没有跑"
      description="app.llm.enabled=false，所以语义维被跳过。「没跑」既不是通过也不是不通过 —— 本页的处方状态是按其余各维的结果如实给出的。"
    />

    <el-collapse>
      <el-collapse-item v-for="item in dimensions" :key="item.dimension" :name="item.dimension">
        <template #title>
          <span class="dimension-title">
            <span>{{ DIMENSION[item.dimension] }}</span>
            <el-tag size="small" :type="labelOf(VERDICT, item.verdict).type">
              {{ labelOf(VERDICT, item.verdict).label }}
            </el-tag>
            <span class="muted">分数 {{ item.score }} · {{ item.latencyMs }} ms</span>
          </span>
        </template>
        <ul class="detail-list">
          <li v-for="(entry, index) in item.detail" :key="index">
            {{ describe(item.dimension, entry) }}
          </li>
        </ul>
      </el-collapse-item>
    </el-collapse>
  </div>
</template>

<style scoped>
.summary {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 12px;
}

.summary-text {
  margin: 12px 0 16px;
  word-break: break-all;
}

.dimension-title {
  display: inline-flex;
  align-items: center;
  gap: 12px;
}

.detail-list {
  margin: 0;
  padding-left: 20px;
}

.detail-list li {
  margin-bottom: 6px;
}
</style>
