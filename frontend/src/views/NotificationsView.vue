<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { listNotifications, markRead } from '@/api/notification'
import { useAuthStore } from '@/stores/auth'
import { EVENT_TYPE } from '@/utils/labels'
import { formatDateTime } from '@/utils/datetime'
import type { ConsultationEventType, NotificationView } from '@/types/api'

/**
 * el-table 的插槽作用域里 `row` 是 any，直接 `EVENT_TYPE[row.eventType]` 会因为
 * 「any 不能作为 Record<ConsultationEventType, string> 的索引」报错。收成一个函数，
 * 顺带让「后端加了新事件类型」在这里退化成显示原值而不是空白。
 */
function eventLabel(type: ConsultationEventType): string {
  return EVENT_TYPE[type] ?? type
}

const router = useRouter()
const auth = useAuthStore()

const rows = ref<NotificationView[]>([])
const total = ref(0)
const page = ref(0) // 后端 page 从 0 起
const size = 20
const unreadOnly = ref(false)
const loading = ref(false)

const totalPages = computed(() => Math.max(1, Math.ceil(total.value / size)))

async function load(): Promise<void> {
  loading.value = true
  try {
    const result = await listNotifications({
      unreadOnly: unreadOnly.value,
      page: page.value,
      size,
    })
    rows.value = result.items
    total.value = result.total
  } catch {
    rows.value = []
    total.value = 0
  } finally {
    loading.value = false
  }
}

onMounted(() => void load())

function changeFilter(): void {
  page.value = 0 // 换筛选条件后停在第 3 页是没意义的
  void load()
}

async function onRead(row: NotificationView): Promise<void> {
  if (row.read) return
  try {
    await markRead(row.id)
    // 就地改这一条，不整页重拉 —— 重拉会让列表在用户眼皮下重排
    row.read = true
  } catch {
    /* 标记失败不影响阅读，下次进来还是未读 */
  }
}

/**
 * 跳转目标。
 *
 * 只有两种 targetType（后端 `NotificationPolicy.TARGET_*`）：
 *  - CONSULTATION + consultationId → 会话页，三种角色都有这个页面
 *  - PRESCRIPTION + prescriptionId → **只有药师有处方页面**；对患者和医生来说
 *    这个 id 没有可去的地方，所以不给链接，而不是随便跳一个看起来相关的页面
 */
function targetOf(row: NotificationView): string | null {
  if (!row.targetId) return null
  if (row.targetType === 'CONSULTATION') return `/consultations/${row.targetId}`
  if (row.targetType === 'PRESCRIPTION' && auth.role === 'PHARMACIST') {
    return `/pharmacist/prescriptions/${row.targetId}`
  }
  return null
}

function open(row: NotificationView): void {
  const path = targetOf(row)
  if (!path) {
    ElMessage.info('这条通知没有可跳转的页面')
    return
  }
  void onRead(row)
  void router.push(path)
}
</script>

<template>
  <div class="page">
    <h2 class="page-title">通知</h2>

    <div class="page-toolbar">
      <el-switch
        v-model="unreadOnly"
        active-text="只看未读"
        @change="changeFilter"
      />
      <el-button :loading="loading" @click="load">刷新</el-button>
      <span class="muted">
        通知是后端消费事件异步写的，没有推送通道 —— 这里不会自动出现新通知，需要手动刷新。
      </span>
    </div>

    <el-table v-loading="loading" :data="rows" border @row-click="open">
      <el-table-column label="" width="60">
        <template #default="{ row }">
          <el-badge v-if="!row.read" is-dot />
        </template>
      </el-table-column>
      <el-table-column prop="title" label="标题" width="200" />
      <el-table-column prop="content" label="内容" show-overflow-tooltip />
      <el-table-column label="事件" width="120">
        <template #default="{ row }">{{ eventLabel(row.eventType) }}</template>
      </el-table-column>
      <el-table-column label="时间" width="150">
        <template #default="{ row }">{{ formatDateTime(row.createdAt) }}</template>
      </el-table-column>
      <el-table-column label="操作" width="110">
        <template #default="{ row }">
          <el-button v-if="!row.read" link type="primary" @click.stop="onRead(row)">
            标记已读
          </el-button>
          <span v-else class="muted">已读</span>
        </template>
      </el-table-column>
      <template #empty>没有通知</template>
    </el-table>

    <el-pagination
      class="pager"
      layout="prev, pager, next, total"
      :total="total"
      :page-size="size"
      :current-page="page + 1"
      @current-change="(p: number) => { page = p - 1; load() }"
    />
    <p class="muted">共 {{ total }} 条 · 第 {{ page + 1 }} / {{ totalPages }} 页</p>
  </div>
</template>

<style scoped>
.pager {
  margin-top: 16px;
}
</style>
