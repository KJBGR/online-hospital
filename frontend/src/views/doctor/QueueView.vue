<script setup lang="ts">
import { onMounted, onUnmounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { doctorQueue, joinConsultation } from '@/api/consultation'
import { useAuthStore } from '@/stores/auth'
import { useDoctorConsultationsStore } from '@/stores/doctorConsultations'
import { formatDateTime } from '@/utils/datetime'
import type { ConsultationView } from '@/types/api'

const router = useRouter()
const auth = useAuthStore()
const doctorConsultations = useDoctorConsultationsStore()

const queue = ref<ConsultationView[]>([])
const loading = ref(false)
const joining = ref<number | null>(null)

let poller: number | undefined

/**
 * 这个队列**只包含 WAITING**（后端 `findByDoctorIdAndStatusOrderByCreatedAtAsc`），
 * 按发起时间升序 —— 最早的排最前，接诊顺序因此是公平的。
 *
 * 接诊之后这条就从队列里消失了，不会再出现「已经接过的还显示接诊按钮」。
 * 它去了哪里、怎么找回来，见 `stores/doctorConsultations`。
 */
async function load(): Promise<void> {
  loading.value = true
  try {
    queue.value = await doctorQueue()
  } catch {
    queue.value = []
  } finally {
    loading.value = false
  }
}

onMounted(() => {
  void load()
  // 队列会随患者发起问诊而变化，10 秒一次足够
  poller = window.setInterval(() => void load(), 10_000)
})

onUnmounted(() => {
  if (poller !== undefined) window.clearInterval(poller)
})

async function doJoin(row: ConsultationView): Promise<void> {
  joining.value = row.id
  try {
    await joinConsultation(row.id)
    doctorConsultations.remember({
      id: row.id,
      patientId: row.patientId,
      chiefComplaint: row.chiefComplaint,
      joinedAt: new Date().toISOString(),
    })
    ElMessage.success('已接诊')
    await router.push(`/consultations/${row.id}`)
  } catch {
    // 413/403/409 都由拦截器提示；重复接诊会 409，刷新一下队列即可
    await load()
  } finally {
    joining.value = null
  }
}
</script>

<template>
  <div class="page">
    <h2 class="page-title">待接诊队列</h2>
    <p class="muted">医生 #{{ auth.profile?.userId }} · 只显示等待接诊的问诊，按发起时间从早到晚。</p>

    <div class="page-toolbar">
      <el-button :loading="loading" @click="load">刷新</el-button>
      <span class="muted">每 10 秒自动刷新</span>
    </div>

    <el-table v-loading="loading" :data="queue" border>
      <el-table-column prop="id" label="编号" width="80" />
      <el-table-column label="患者" width="110">
        <template #default="{ row }">患者 #{{ row.patientId }}</template>
      </el-table-column>
      <el-table-column prop="chiefComplaint" label="主诉" show-overflow-tooltip />
      <el-table-column label="发起时间" width="150">
        <template #default="{ row }">{{ formatDateTime(row.createdAt) }}</template>
      </el-table-column>
      <el-table-column label="操作" width="120">
        <template #default="{ row }">
          <el-button
            type="primary"
            size="small"
            :loading="joining === row.id"
            @click="doJoin(row)"
          >
            接诊
          </el-button>
        </template>
      </el-table-column>
      <template #empty>队列是空的。患者在患者端「我的挂号」里付款后发起问诊，这里就会出现。</template>
    </el-table>
  </div>
</template>
