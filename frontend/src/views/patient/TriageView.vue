<script setup lang="ts">
import { ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { suggestDepartment } from '@/api/triage'
import { formatDate } from '@/utils/datetime'
import type { TriageSuggestion } from '@/types/api'

const router = useRouter()

/**
 * 患者自己写的症状自述。**不做本地预校验的「关键词提示」**：
 * 在前端拿一份关键词表提示「你这句话里没有可识别的症状」，等于把规则表复制了一份出来，
 * 两边迟早不一致，而患者看到的会是一个和后端判断冲突的提示。
 * 长度上限交给后端（200 字），超了它回 400，消息直接展示。
 */
const symptom = ref('')
const loading = ref(false)
const suggestion = ref<TriageSuggestion | null>(null)

/** 用上次提交的那句话做标题，不用输入框里正在改的内容 —— 否则结论和文字会对不上。 */
const answeredFor = ref('')

async function ask(): Promise<void> {
  const text = symptom.value.trim()
  if (!text) {
    ElMessage.warning('请先描述一下症状')
    return
  }

  loading.value = true
  try {
    const result = await suggestDepartment(text)
    suggestion.value = result
    answeredFor.value = text
  } catch {
    // 400（超过 200 字）与网络错误都由拦截器提示过了。
    // 这里把上一次的结论清掉：留着它会让患者以为这是新问题的答案。
    suggestion.value = null
    answeredFor.value = ''
  } finally {
    loading.value = false
  }
}

/**
 * 「结论从哪来」的一句话。
 *
 * 说清楚它不是礼貌问题：命中规则表 = 同一句话永远同一个答案，
 * 模型判断的 = 换台机器、换个模型都可能不一样。
 * 患者据此决定要不要把这句话当成依据。
 */
function sourceText(result: TriageSuggestion): string {
  switch (result.matchedBy) {
    case 'RULE':
      return '依据关键词表匹配'
    case 'LLM':
      return result.cached ? '模型判断（来自缓存，未重复调用）' : '模型判断'
    default:
      return '未能给出建议'
  }
}

function sourceTagType(result: TriageSuggestion): 'success' | 'warning' | 'info' {
  switch (result.matchedBy) {
    case 'RULE':
      return 'success'
    case 'LLM':
      return 'warning'
    default:
      return 'info'
  }
}

function doctorName(realName: string | null, doctorId: number): string {
  return realName ?? `医生 #${doctorId}`
}

/**
 * 去挂号页。
 *
 * **把症状一起带过去**：挂号页的 departmentId 是必选的，而患者在这个页面上
 * 刚做完的选择不应该让他再选一次。query 里只传 id —— 科室名、医生名都以挂号页
 * 自己查到的为准，避免两个页面的数据不一致时显示成两种说法。
 */
function goBook(departmentId: number): void {
  void router.push({ path: '/patient/book', query: { departmentId: String(departmentId) } })
}
</script>

<template>
  <div class="page">
    <h2 class="page-title">分诊建议</h2>

    <el-alert
      type="info"
      :closable="false"
      show-icon
      title="这里给的是建议，不是诊断"
      description="描述一下不舒服的地方，我们按症状推荐科室和可约医生。最终看哪位医生仍由你决定；紧急情况请直接就医。"
    />

    <div class="ask">
      <el-input
        v-model="symptom"
        type="textarea"
        :rows="3"
        maxlength="200"
        show-word-limit
        placeholder="例如：胸闷心慌两天，晚上躺下更明显"
        @keyup.enter.ctrl="ask"
      />
      <div class="ask-actions">
        <el-button type="primary" :loading="loading" @click="ask">获取建议</el-button>
        <span class="hint">Ctrl + Enter 也可以提交</span>
      </div>
    </div>

    <template v-if="suggestion">
      <el-divider />

      <div class="result-head">
        <span class="asked">「{{ answeredFor }}」</span>
        <el-tag :type="sourceTagType(suggestion)" size="small">{{ sourceText(suggestion) }}</el-tag>
      </div>

      <el-alert
        v-if="suggestion.matchedBy === 'NONE'"
        type="warning"
        :closable="false"
        show-icon
        title="没有匹配到合适的科室"
        :description="suggestion.note"
      />
      <template v-else>
        <p class="note">{{ suggestion.note }}</p>

        <el-descriptions v-if="suggestion.department" :column="2" border>
          <el-descriptions-item label="建议科室">
            {{ suggestion.department.name }}
          </el-descriptions-item>
          <el-descriptions-item label="科室编码">
            {{ suggestion.department.code }}
          </el-descriptions-item>
        </el-descriptions>

        <div v-if="suggestion.department" class="book-row">
          <el-button type="primary" @click="goBook(suggestion.department.id)">
            去这个科室挂号
          </el-button>
        </div>

        <h3 class="section-title">该科室近 7 天可约的医生</h3>
        <el-table :data="suggestion.doctors" border>
          <el-table-column label="医生">
            <template #default="{ row }">{{ doctorName(row.realName, row.doctorId) }}</template>
          </el-table-column>
          <el-table-column label="最早可约" width="140">
            <template #default="{ row }">{{ formatDate(row.earliestDate) }}</template>
          </el-table-column>
          <el-table-column label="7 天内余号合计" width="150">
            <template #default="{ row }">{{ row.availableSlots }}</template>
          </el-table-column>
          <template #empty>
            <span class="muted">该科室近 7 天没有可约号源，换一天或换个科室看看</span>
          </template>
        </el-table>
      </template>

      <p class="disclaimer">
        余号是「近 7 天的合计」，某一天的号可能已经没了；挂号页上看到的那一天才是准的。
      </p>
    </template>
  </div>
</template>

<style scoped>
.ask {
  margin-top: 16px;
}

.ask-actions {
  display: flex;
  align-items: center;
  gap: 12px;
  margin-top: 12px;
}

.hint,
.muted {
  color: #909399;
  font-size: 12px;
}

.result-head {
  display: flex;
  align-items: center;
  gap: 10px;
  margin-bottom: 12px;
}

.asked {
  font-weight: 600;
}

.note {
  margin: 0 0 12px;
  color: #606266;
}

.book-row {
  margin: 16px 0;
}

.section-title {
  margin: 20px 0 12px;
  font-size: 15px;
}

.disclaimer {
  margin-top: 12px;
  color: #909399;
  font-size: 12px;
}
</style>
