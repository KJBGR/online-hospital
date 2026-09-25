<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { myConsultations } from '@/api/consultation'
import { formatDateTime } from '@/utils/datetime'
import { CONSULTATION_STATUS, labelOf } from '@/utils/labels'
import type { ConsultationView } from '@/types/api'

const router = useRouter()
const consultations = ref<ConsultationView[]>([])
const loading = ref(false)

async function load(): Promise<void> {
  loading.value = true
  try {
    consultations.value = await myConsultations()
  } catch {
    consultations.value = []
  } finally {
    loading.value = false
  }
}

onMounted(load)
</script>

<template>
  <div class="page">
    <h2 class="page-title">我的问诊</h2>

    <div class="page-toolbar">
      <el-button :loading="loading" @click="load">刷新</el-button>
    </div>

    <el-table v-loading="loading" :data="consultations" border>
      <el-table-column prop="id" label="编号" width="80" />
      <el-table-column label="医生" width="110">
        <template #default="{ row }">医生 #{{ row.doctorId }}</template>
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
      <el-table-column label="操作" width="110">
        <template #default="{ row }">
          <el-button size="small" type="primary" @click="router.push(`/consultations/${row.id}`)">
            进入
          </el-button>
        </template>
      </el-table-column>
      <template #empty>还没有问诊记录。先挂号，付款后就能发起问诊。</template>
    </el-table>
  </div>
</template>
