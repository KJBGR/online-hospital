<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { listDepartments } from '@/api/department'
import { listSchedules } from '@/api/schedule'
import { book } from '@/api/appointment'
import { ApiError } from '@/api/client'
import { addDays } from '@/utils/datetime'
import { SCHEDULE_STATUS, labelOf } from '@/utils/labels'
import type { DepartmentView, ScheduleView } from '@/types/api'

const route = useRoute()
const router = useRouter()

const departments = ref<DepartmentView[]>([])
const schedules = ref<ScheduleView[]>([])
const loading = ref(false)
const booking = ref<number | null>(null)

const departmentId = ref<number | null>(null)
const from = ref(addDays(new Date(), 0))
const days = ref(7)

/**
 * 科室列表来自后端。
 *
 * 这一层不能省、也不能写死 id：`department` 表的种子 INSERT 不含 id（自增），
 * 纯按迁移建出来的库是 1..4，开发库是 5 起 —— 写死就会指到别的科室去。
 *
 * `?departmentId=` 是分诊页带过来的（患者刚在该页看完建议，不该让他再选一次）。
 * 只认**列表里真的存在**的那个 id：从收藏夹、从聊天记录点进来的链接里可能带着一个
 * 早就停用的科室，那时按「没带参数」处理，而不是让下拉框显示一个查不到的科室名。
 */
onMounted(async () => {
  try {
    departments.value = await listDepartments()
    departmentId.value = pickInitialDepartment()
  } catch {
    // 拦截器已提示
  }
})

function pickInitialDepartment(): number | null {
  const wanted = Number(route.query.departmentId)
  const matched = departments.value.find((item) => item.id === wanted)
  return matched?.id ?? departments.value[0]?.id ?? null
}

watch([departmentId, from, days], () => void load())

async function load(): Promise<void> {
  if (departmentId.value === null) return
  loading.value = true
  try {
    schedules.value = await listSchedules({
      departmentId: departmentId.value,
      from: from.value,
      days: days.value,
    })
  } catch {
    schedules.value = []
  } finally {
    loading.value = false
  }
}

/**
 * 能不能挂号，看的是**余量而不是状态**。
 *
 * 后端 `ScheduleStatus.acceptable()` 只判断 OPEN，而真正扣号的那条 SQL
 * 要求 `remaining_slots > 0 AND status = 'OPEN'` 两个条件同时成立 ——
 * 于是存在「状态 OPEN 但余量为 0」的行。只看 status 放按钮，点下去必然是一个 409。
 */
function bookable(row: ScheduleView): boolean {
  return row.status === 'OPEN' && row.remainingSlots > 0
}

async function doBook(row: ScheduleView): Promise<void> {
  booking.value = row.id
  try {
    // Idempotency-Key 交给后端去重：网络重试或用户连点都只会产生一次挂号。
    // 它和限流是两件事，别指望其中一个能替代另一个。
    const appointment = await book(row.id, crypto.randomUUID())
    ElMessage.success(`挂号成功，号序 ${appointment.seqNo}，请在 15 分钟内完成付款`)
    await router.push('/patient/appointments')
  } catch (error) {
    // 1001 号源已满 / 1003 请勿重复预约 / 429 限流 —— 具体原因都在 message 里，
    // 拦截器已经提示过，这里只负责不再往下走。
    if (error instanceof ApiError && error.code === 1003) {
      await router.push('/patient/appointments')
    }
  } finally {
    booking.value = null
  }
}
</script>

<template>
  <div class="page">
    <h2 class="page-title">预约挂号</h2>

    <el-alert
      class="card-gap"
      type="info"
      :closable="false"
      show-icon
      title="医生一栏显示的是编号"
      description="排班接口只返回 doctorId，后端没有「按科室查医生姓名」的接口，所以这里不显示姓名 —— 与其编一个，不如显示编号。"
    />

    <div class="page-toolbar">
      <el-select v-model="departmentId" placeholder="选择科室" style="width: 200px">
        <el-option
          v-for="department in departments"
          :key="department.id"
          :label="department.name"
          :value="department.id"
        />
      </el-select>

      <el-date-picker v-model="from" type="date" value-format="YYYY-MM-DD" placeholder="起始日期" />

      <el-select v-model="days" style="width: 130px">
        <el-option :value="1" label="1 天" />
        <el-option :value="3" label="3 天" />
        <el-option :value="7" label="7 天" />
        <el-option :value="14" label="14 天" />
        <el-option :value="31" label="31 天" />
      </el-select>

      <el-button :loading="loading" @click="load">刷新</el-button>
    </div>

    <el-table v-loading="loading" :data="schedules" border>
      <el-table-column prop="workDate" label="日期" width="130" />
      <el-table-column label="时段" width="90">
        <template #default="{ row }">{{ row.period === 'AM' ? '上午' : '下午' }}</template>
      </el-table-column>
      <el-table-column label="医生" width="110">
        <template #default="{ row }">医生 #{{ row.doctorId }}</template>
      </el-table-column>
      <el-table-column label="余号" width="110">
        <template #default="{ row }">{{ row.remainingSlots }} / {{ row.totalSlots }}</template>
      </el-table-column>
      <el-table-column label="状态" width="110">
        <template #default="{ row }">
          <el-tag :type="labelOf(SCHEDULE_STATUS, row.status).type">
            {{ labelOf(SCHEDULE_STATUS, row.status).label }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column label="操作">
        <template #default="{ row }">
          <el-button
            type="primary"
            size="small"
            :disabled="!bookable(row)"
            :loading="booking === row.id"
            @click="doBook(row)"
          >
            {{ bookable(row) ? '挂号' : '已满' }}
          </el-button>
        </template>
      </el-table-column>
      <template #empty>这个科室在所选区间内没有排班</template>
    </el-table>
  </div>
</template>
