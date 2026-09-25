<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { getConsultation } from '@/api/consultation'
import { useDoctorConsultationsStore } from '@/stores/doctorConsultations'
import { CONSULTATION_STATUS, labelOf } from '@/utils/labels'
import { formatDateTime } from '@/utils/datetime'
import type { ConsultationView } from '@/types/api'

const router = useRouter()
const doctorConsultations = useDoctorConsultationsStore()

const rows = ref<ConsultationView[]>([])
const loading = ref(false)

/**
 * 「我接诊过的问诊」 —— 这份列表的 id 来自本地记录，状态一律现场从接口拉。
 *
 * 为什么会这样（后端的两处缺口）：`/consultations/mine` 是患者专属；
 * `doctor-queue` 只回 WAITING。接诊之后没有任何接口能按医生列出问诊。
 * 所以这里记的是「我点过接诊的那些 id」，而不是任何状态的真相 ——
 * 真相应答以 `GET /consultations/{id}` 的返回为准，本地这份要是过期了，
 * 拉取会失败（404），那就把它从列表里去掉。
 */
async function load(): Promise<void> {
  loading.value = true
  const results = await Promise.all(
    doctorConsultations.list.map(async (entry) => {
      try {
        return await getConsultation(entry.id)
      } catch {
        return null
      }
    }),
  )

  const alive: ConsultationView[] = []
  results.forEach((item, index) => {
    if (item) {
      alive.push(item)
    } else {
      const stale = doctorConsultations.list[index]
      if (stale) doctorConsultations.forget(stale.id)
    }
  })

  rows.value = alive
  loading.value = false
}
</script>

<template>
  <div class="page">
    <h2 class="page-title">我的问诊</h2>

    <el-alert
      class="card-gap"
      type="warning"
      :closable="false"
      show-icon
      title="这份列表记在本地"
      description="后端没有「按医生查问诊」的接口：/consultations/mine 是患者专属，doctor-queue 只返回待接诊的。所以接诊过的问诊靠浏览器本地记录，换一台机器或清了缓存就看不到了。状态本身仍然每次从接口实时拉取。"
    />

    <div class="page-toolbar">
      <el-button :loading="loading" @click="load">刷新</el-button>
      <el-button @click="router.push('/doctor/queue')">去待接诊队列</el-button>
    </div>

    <el-table v-loading="loading" :data="rows" border>
      <el-table-column prop="id" label="编号" width="80" />
      <el-table-column label="患者" width="110">
        <template #default="{ row }">患者 #{{ row.patientId }}</template>
      </el-table-column>
      <el-table-column label="状态" width="110">
        <template #default="{ row }">
          <el-tag :type="labelOf(CONSULTATION_STATUS, row.status).type">
            {{ labelOf(CONSULTATION_STATUS, row.status).label }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column prop="chiefComplaint" label="主诉" show-overflow-tooltip />
      <el-table-column label="发起时间" width="150">
        <template #default="{ row }">{{ formatDateTime(row.createdAt) }}</template>
      </el-table-column>
      <el-table-column label="操作" width="180">
        <template #default="{ row }">
          <el-button size="small" @click="router.push(`/consultations/${row.id}`)">进入</el-button>
          <el-button
            v-if="row.status === 'IN_PROGRESS'"
            size="small"
            type="primary"
            @click="router.push(`/doctor/prescribe/${row.id}`)"
          >
            开方
          </el-button>
        </template>
      </el-table-column>
      <template #empty>还没有接诊记录</template>
    </el-table>
  </div>
</template>
