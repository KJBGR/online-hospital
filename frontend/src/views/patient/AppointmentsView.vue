<script setup lang="ts">
import { onMounted, onUnmounted, reactive, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { cancel, myAppointments, pay } from '@/api/appointment'
import { createConsultation } from '@/api/consultation'
import { ApiError } from '@/api/client'
import { countdown, formatDateTime } from '@/utils/datetime'
import { APPOINTMENT_STATUS, labelOf } from '@/utils/labels'
import type { AppointmentView } from '@/types/api'

const router = useRouter()

const appointments = ref<AppointmentView[]>([])
const loading = ref(false)
const acting = ref<number | null>(null)

/** 每秒推进一次，让待付款的倒计时真的在走。 */
const now = ref(Date.now())
let ticker: number | undefined

const consultDialog = reactive({
  visible: false,
  appointmentId: 0,
  chiefComplaint: '',
  submitting: false,
})

onMounted(async () => {
  await load()
  ticker = window.setInterval(() => (now.value = Date.now()), 1000)
})

onUnmounted(() => {
  if (ticker !== undefined) window.clearInterval(ticker)
})

async function load(): Promise<void> {
  loading.value = true
  try {
    appointments.value = await myAppointments()
  } catch {
    appointments.value = []
  } finally {
    loading.value = false
  }
}

/**
 * 这个倒计时只是提示。
 *
 * 到点之后真正把状态改成 EXPIRED 的是服务端的 XXL-Job（延迟队列 + 全表兜底扫描），
 * 前端不做本地改状态 —— 否则刷新一次就会看到状态跳回去。
 */
function remainText(row: AppointmentView): string {
  const state = countdown(row.expiresAt, now.value)
  return state.expired ? '已超时（待服务端回收）' : `剩余 ${state.text}`
}

async function doPay(row: AppointmentView): Promise<void> {
  acting.value = row.id
  try {
    await pay(row.id)
    ElMessage.success('付款成功')
    await load()
  } catch {
    // 已取消/已超时的单付款会 409（1005 状态不允许），拦截器已提示
  } finally {
    acting.value = null
  }
}

async function doCancel(row: AppointmentView): Promise<void> {
  try {
    await ElMessageBox.confirm('取消后号源会立即释放，确定吗？', '取消挂号', {
      type: 'warning',
      confirmButtonText: '确定取消',
      cancelButtonText: '再想想',
    })
  } catch {
    return // 用户点了「再想想」
  }

  acting.value = row.id
  try {
    await cancel(row.id)
    ElMessage.success('已取消')
    await load()
  } catch {
    // 已过状态（比如已经进入问诊）会 409
  } finally {
    acting.value = null
  }
}

function openConsult(row: AppointmentView): void {
  consultDialog.appointmentId = row.id
  consultDialog.chiefComplaint = ''
  consultDialog.visible = true
}

async function submitConsult(): Promise<void> {
  if (!consultDialog.chiefComplaint.trim()) {
    ElMessage.warning('请填写主诉')
    return
  }
  consultDialog.submitting = true
  try {
    const consultation = await createConsultation({
      appointmentId: consultDialog.appointmentId,
      chiefComplaint: consultDialog.chiefComplaint.trim(),
    })
    consultDialog.visible = false
    ElMessage.success('已发起问诊，等待医生接诊')
    await router.push(`/consultations/${consultation.id}`)
  } catch (error) {
    // 只有 BOOKED 能发起问诊；待付款的单会 409（1005）
    if (error instanceof ApiError && error.code === 1005) {
      ElMessage.warning('这张挂号单当前状态不能发起问诊，请先付款')
    }
  } finally {
    consultDialog.submitting = false
  }
}
</script>

<template>
  <div class="page">
    <h2 class="page-title">我的挂号</h2>

    <div class="page-toolbar">
      <el-button :loading="loading" @click="load">刷新</el-button>
      <el-button type="primary" @click="router.push('/patient/book')">去挂号</el-button>
    </div>

    <el-table v-loading="loading" :data="appointments" border>
      <el-table-column prop="id" label="单号" width="80" />
      <el-table-column label="号序" width="70">
        <template #default="{ row }">{{ row.seqNo }}</template>
      </el-table-column>
      <el-table-column label="医生" width="110">
        <template #default="{ row }">医生 #{{ row.doctorId }}</template>
      </el-table-column>
      <el-table-column label="状态" width="110">
        <template #default="{ row }">
          <el-tag :type="labelOf(APPOINTMENT_STATUS, row.status).type">
            {{ labelOf(APPOINTMENT_STATUS, row.status).label }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column label="创建时间" width="150">
        <template #default="{ row }">{{ formatDateTime(row.createdAt) }}</template>
      </el-table-column>
      <el-table-column label="付款时限" width="200">
        <template #default="{ row }">
          <span v-if="row.status === 'PENDING_PAYMENT'" class="countdown">
            {{ remainText(row) }}
          </span>
          <span v-else class="muted">-</span>
        </template>
      </el-table-column>
      <el-table-column label="操作">
        <template #default="{ row }">
          <template v-if="row.status === 'PENDING_PAYMENT'">
            <el-button
              type="primary"
              size="small"
              :loading="acting === row.id"
              @click="doPay(row)"
            >
              付款
            </el-button>
            <el-button size="small" :loading="acting === row.id" @click="doCancel(row)">
              取消
            </el-button>
          </template>
          <template v-else-if="row.status === 'BOOKED'">
            <el-button type="primary" size="small" @click="openConsult(row)">发起问诊</el-button>
            <el-button size="small" :loading="acting === row.id" @click="doCancel(row)">
              取消
            </el-button>
          </template>
          <span v-else class="muted">-</span>
        </template>
      </el-table-column>
      <template #empty>还没有挂号单</template>
    </el-table>

    <el-dialog v-model="consultDialog.visible" title="发起问诊" width="480px">
      <el-form label-position="top">
        <el-form-item label="主诉">
          <el-input
            v-model="consultDialog.chiefComplaint"
            type="textarea"
            :rows="4"
            maxlength="2000"
            show-word-limit
            placeholder="例如：咳嗽三天，伴低热"
          />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="consultDialog.visible = false">取消</el-button>
        <el-button type="primary" :loading="consultDialog.submitting" @click="submitConsult">
          提交
        </el-button>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.countdown {
  color: #e6a23c;
}
</style>
