<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { dispense, getPrescription, reviewPrescription } from '@/api/prescription'
import { ApiError } from '@/api/client'
import ReviewPanel from '@/components/ReviewPanel.vue'
import { PRESCRIPTION_STATUS, RISK_LEVEL, labelOf } from '@/utils/labels'
import { formatDateTime } from '@/utils/datetime'
import type { PrescriptionDetailView, ReviewView } from '@/types/api'

const route = useRoute()
const router = useRouter()
const id = Number(route.params.id)

const detail = ref<PrescriptionDetailView | null>(null)
const review = ref<ReviewView | null>(null)
const loading = ref(false)
const reviewing = ref(false)
const dispensing = ref(false)

const status = computed(() => detail.value?.prescription.status ?? null)

/**
 * 四维明细**只在复核的响应里**有。
 *
 * `GET /prescriptions/{id}` 返回的是处方本体 + 明细，里面只有一句话的
 * `reviewSummary`（后端落库的摘要串，各维结论已经写在里面了）。
 * 详情接口**没有**四维结构，所以这份明细要么来自刚才这次复核，
 * 要么来自开方时（医生那一侧）的响应 —— 刷新页面就没了。
 *
 * 这是后端接口的形状，不是前端偷懒；本页不为了好看去编造一份四维出来。
 */
async function load(): Promise<void> {
  loading.value = true
  try {
    detail.value = await getPrescription(id)
  } catch {
    detail.value = null
  } finally {
    loading.value = false
  }
}

onMounted(() => void load())

/**
 * 复核 = **真的重跑一次审方**，不是「查看结论」。
 *
 * 所以它只在 PENDING_REVIEW 可用（服务端也会挡：非待审状态抛 409/1005）。
 * 一张已经 APPROVED 的处方点这个按钮不会拿到旧结论，只会拿到一个错误 ——
 * 所以按钮本身只在待审时出现，而不是让它点了报错。
 */
async function doReview(): Promise<void> {
  reviewing.value = true
  try {
    review.value = await reviewPrescription(id)
    ElMessage.success('审方已重跑，结论如下')
    await load()
  } catch (error) {
    if (error instanceof ApiError && error.code === 1005) {
      ElMessage.warning('这张处方已不在待审状态，无法重跑审方')
    }
  } finally {
    reviewing.value = false
  }
}

async function doDispense(): Promise<void> {
  try {
    await ElMessageBox.confirm(
      '发药是终态，之后不能撤销。确认药已经交到患者手里了吗？',
      '确认发药',
      { type: 'warning', confirmButtonText: '确认发药', cancelButtonText: '再想想' },
    )
  } catch {
    return // 用户点了取消
  }

  dispensing.value = true
  try {
    detail.value = await dispense(id)
    ElMessage.success('已发药')
  } catch (error) {
    // 1007 = 处方未过审。理论上按钮不会长在非 APPROVED 的处方上，
    // 但审核状态可能在别处被改（另一个药师、或者一次重跑），所以这条要留着。
    if (error instanceof ApiError && error.code === 1007) {
      ElMessage.warning('处方未过审，不能发药')
      await load()
    }
  } finally {
    dispensing.value = false
  }
}
</script>

<template>
  <div class="page">
    <h2 class="page-title">处方审方</h2>

    <div v-loading="loading">
      <el-card v-if="detail">
        <template #header>
          <div class="header">
            <span>处方号 {{ detail.prescription.prescriptionNo }}</span>
            <el-tag :type="labelOf(PRESCRIPTION_STATUS, detail.prescription.status).type">
              {{ labelOf(PRESCRIPTION_STATUS, detail.prescription.status).label }}
            </el-tag>
            <el-tag v-if="detail.prescription.riskLevel" :type="labelOf(RISK_LEVEL, detail.prescription.riskLevel).type">
              综合风险：{{ labelOf(RISK_LEVEL, detail.prescription.riskLevel).label }}
            </el-tag>
          </div>
        </template>

        <div class="meta-row">
          <span>问诊 #{{ detail.prescription.consultationId }}</span>
          <span>患者 #{{ detail.prescription.patientId }}</span>
          <span>医生 #{{ detail.prescription.doctorId }}</span>
          <span class="muted">开方 {{ formatDateTime(detail.prescription.createdAt) }}</span>
        </div>

        <p v-if="detail.prescription.reviewSummary" class="summary">
          <strong>上次审方摘要：</strong>{{ detail.prescription.reviewSummary }}
        </p>

        <div class="page-toolbar">
          <el-button
            v-if="status === 'PENDING_REVIEW'"
            type="primary"
            :loading="reviewing"
            @click="doReview"
          >
            复核（重跑审方）
          </el-button>
          <el-button
            v-if="status === 'APPROVED'"
            type="success"
            :loading="dispensing"
            @click="doDispense"
          >
            发药
          </el-button>
          <el-button @click="router.push('/pharmacist/pending')">回队列</el-button>
          <el-button @click="router.push(`/consultations/${detail.prescription.consultationId}`)">
            查看问诊
          </el-button>
        </div>

        <el-alert
          v-if="status === 'PENDING_REVIEW' && !review"
          class="card-gap"
          type="info"
          :closable="false"
          show-icon
          title="四维明细要点「复核」才会出来"
          description="详情接口只回一句话摘要。完整的分维结论是复核（POST /prescriptions/{id}/review）的返回值 —— 那是一次真的重跑，会更新处方状态，所以它不是「查看」按钮。"
        />

        <el-alert
          v-if="status === 'REJECTED'"
          class="card-gap"
          type="error"
          :closable="false"
          show-icon
          title="这张处方已被驳回，不能发药"
          description="驳回不是终态：医生可以重新开一张。这一张只作记录保留。"
        />

        <el-alert
          v-if="status === 'DISPENSED'"
          class="card-gap"
          type="success"
          :closable="false"
          show-icon
          title="已发药，流程结束"
        />

        <h3>药品明细</h3>
        <el-table :data="detail.items" border>
          <el-table-column label="药品" width="140">
            <template #default="{ row }">#{{ row.drugId }}</template>
          </el-table-column>
          <el-table-column label="单次剂量" width="140">
            <template #default="{ row }">{{ row.dosage }} {{ row.dosageUnit }}</template>
          </el-table-column>
          <el-table-column prop="frequency" label="频次" width="100" />
          <el-table-column prop="timesPerDay" label="次/日" width="90" />
          <el-table-column prop="durationDays" label="天数" width="90" />
          <el-table-column prop="route" label="途径" width="100" />
          <el-table-column prop="quantity" label="数量" width="90" />
          <template #empty>这张处方没有明细</template>
        </el-table>
      </el-card>

      <el-empty v-else-if="!loading" description="处方不存在，或者它不属于你（后端对这两种情况回同一个 404）" />
    </div>

    <el-card v-if="review" class="card-gap">
      <template #header>本次审方结论（刚跑的）</template>
      <ReviewPanel :review="review" />
    </el-card>
  </div>
</template>

<style scoped>
.header {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 12px;
}

.meta-row {
  display: flex;
  flex-wrap: wrap;
  gap: 16px;
  margin-bottom: 12px;
}

.summary {
  margin: 0 0 12px;
  word-break: break-all;
}
</style>
