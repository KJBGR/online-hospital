<script setup lang="ts">
import { onMounted, onUnmounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { pendingPrescriptions } from '@/api/prescription'
import { PRESCRIPTION_STATUS, RISK_LEVEL, labelOf } from '@/utils/labels'
import { formatDateTime } from '@/utils/datetime'
import type { PrescriptionView } from '@/types/api'

const router = useRouter()

const rows = ref<PrescriptionView[]>([])
const loading = ref(false)

let poller: number | undefined

/**
 * 待审队列只含 `PENDING_REVIEW`，按 createdAt 升序（`findByStatusOrderByCreatedAtAsc`）。
 *
 * ⚠️ 这里**看不到干净处方**：默认配置（LLM 关）下语义维是 SKIPPED，而 SKIPPED 对聚合结论
 * 没有任何影响，所以一张没有相互作用的方子直接就是 APPROVED —— 不进这个队列。
 * 队列里的是「有维度给出了 WARN/BLOCK」或者「有维度 ERROR 而卡在待审」的那些。
 * 演示时如果队列是空的，多半是方子太干净，不是接口坏了。
 */
async function load(): Promise<void> {
  loading.value = true
  try {
    rows.value = await pendingPrescriptions()
  } catch {
    rows.value = []
  } finally {
    loading.value = false
  }
}

onMounted(() => {
  void load()
  poller = window.setInterval(() => void load(), 10_000)
})

onUnmounted(() => {
  if (poller !== undefined) window.clearInterval(poller)
})
</script>

<template>
  <div class="page">
    <h2 class="page-title">待审处方</h2>
    <p class="muted">只列出状态为「待审」的处方，按开方时间从早到晚。</p>

    <div class="page-toolbar">
      <el-button :loading="loading" @click="load">刷新</el-button>
      <span class="muted">每 10 秒自动刷新</span>
    </div>

    <el-table v-loading="loading" :data="rows" border>
      <el-table-column prop="prescriptionNo" label="处方号" width="180" />
      <el-table-column label="患者" width="100">
        <template #default="{ row }">#{{ row.patientId }}</template>
      </el-table-column>
      <el-table-column label="医生" width="100">
        <template #default="{ row }">#{{ row.doctorId }}</template>
      </el-table-column>
      <el-table-column label="状态" width="100">
        <template #default="{ row }">
          <el-tag :type="labelOf(PRESCRIPTION_STATUS, row.status).type">
            {{ labelOf(PRESCRIPTION_STATUS, row.status).label }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column label="风险" width="100">
        <template #default="{ row }">
          <el-tag v-if="row.riskLevel" :type="labelOf(RISK_LEVEL, row.riskLevel).type">
            {{ labelOf(RISK_LEVEL, row.riskLevel).label }}
          </el-tag>
          <span v-else class="muted">-</span>
        </template>
      </el-table-column>
      <el-table-column prop="reviewSummary" label="上次审方摘要" show-overflow-tooltip />
      <el-table-column label="开方时间" width="150">
        <template #default="{ row }">{{ formatDateTime(row.createdAt) }}</template>
      </el-table-column>
      <el-table-column label="操作" width="100">
        <template #default="{ row }">
          <el-button
            type="primary"
            size="small"
            @click="router.push(`/pharmacist/prescriptions/${row.id}`)"
          >
            复核
          </el-button>
        </template>
      </el-table-column>
      <template #empty>没有待审处方</template>
    </el-table>
  </div>
</template>
