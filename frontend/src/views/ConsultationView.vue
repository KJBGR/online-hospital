<script setup lang="ts">
import { computed, nextTick, onMounted, onUnmounted, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import {
  getConsultation,
  joinConsultation,
  listMessages,
  sendMessage,
  timeline,
} from '@/api/consultation'
import { prescriptionsOfConsultation } from '@/api/prescription'
import { ApiError } from '@/api/client'
import { useAuthStore } from '@/stores/auth'
import { useDoctorConsultationsStore } from '@/stores/doctorConsultations'
import { formatFull, formatTime } from '@/utils/datetime'
import {
  CONSULTATION_STATUS,
  EVENT_TYPE,
  PRESCRIPTION_STATUS,
  RISK_LEVEL,
  labelOf,
} from '@/utils/labels'
import type {
  ConsultationView as Consultation,
  EventView,
  MessageView,
  PrescriptionView,
} from '@/types/api'

const route = useRoute()
const router = useRouter()
const auth = useAuthStore()
const doctorConsultations = useDoctorConsultationsStore()

const id = Number(route.params.id)

const detail = ref<Consultation | null>(null)
const messages = ref<MessageView[]>([])
const events = ref<EventView[]>([])
const prescriptions = ref<PrescriptionView[]>([])

const loading = ref(false)
const sending = ref(false)
const joining = ref(false)
const draft = ref('')
const listRef = ref<HTMLElement>()

/** 增量轮询的游标：后端按 `id > afterId` 取，所以它是**已收到的最后一条 id**。 */
let lastId = 0
let poller: number | undefined

const isDoctor = computed(() => auth.role === 'DOCTOR')
const isMine = (message: MessageView) => message.senderId === auth.profile?.userId

/** 后端只在 IN_PROGRESS / PENDING_REVIEW 两个状态接受消息（acceptsMessages）。 */
const canSpeak = computed(
  () =>
    detail.value !== null &&
    (detail.value.status === 'IN_PROGRESS' || detail.value.status === 'PENDING_REVIEW') &&
    (auth.role === 'PATIENT' || auth.role === 'DOCTOR'),
)

const canJoin = computed(() => isDoctor.value && detail.value?.status === 'WAITING')

const canPrescribe = computed(
  () => isDoctor.value && detail.value?.status === 'IN_PROGRESS',
)

async function loadDetail(): Promise<void> {
  loading.value = true
  try {
    detail.value = await getConsultation(id)
  } catch {
    detail.value = null
  } finally {
    loading.value = false
  }
}

async function loadMessages(): Promise<void> {
  const all = await listMessages(id)
  messages.value = all
  lastId = all.length > 0 ? all[all.length - 1]!.id : 0
  await scrollToBottom()
}

/**
 * 拉一次增量。
 *
 * 没有 WebSocket，只能轮询；3 秒是「对话够快」和「别把后端打满」之间的取舍。
 * 失败静默：网络抖一下不该在聊天界面上弹错误框。
 */
async function pollOnce(): Promise<void> {
  try {
    const fresh = await listMessages(id, lastId)
    if (fresh.length === 0) return
    messages.value.push(...fresh)
    lastId = fresh[fresh.length - 1]!.id
    await scrollToBottom()
  } catch {
    // 静默
  }
}

async function loadSide(): Promise<void> {
  try {
    events.value = await timeline(id)
  } catch {
    events.value = []
  }
  try {
    prescriptions.value = await prescriptionsOfConsultation(id)
  } catch {
    prescriptions.value = []
  }
}

async function scrollToBottom(): Promise<void> {
  await nextTick()
  if (listRef.value) listRef.value.scrollTop = listRef.value.scrollHeight
}

onMounted(async () => {
  await loadDetail()
  try {
    await loadMessages()
  } catch {
    // 拦截器已提示（403/404 都可能：不是参与者就看不到）
  }
  void loadSide()
  poller = window.setInterval(() => void pollOnce(), 3000)
})

onUnmounted(() => {
  if (poller !== undefined) window.clearInterval(poller)
})

async function send(): Promise<void> {
  const content = draft.value.trim()
  if (!content) return

  sending.value = true
  try {
    const message = await sendMessage(id, {
      content,
      contentType: 'TEXT',
      // 重发同一条要带同一个 clientMsgId；这里是首次提交，新生成一个
      clientMsgId: crypto.randomUUID(),
    })
    // 直接把返回的那条接上，并把游标推到它 —— 否则下一轮轮询会把同一条再拉一遍
    messages.value.push(message)
    lastId = message.id
    draft.value = ''
    await scrollToBottom()
  } catch (error) {
    if (error instanceof ApiError && error.code === 1005) {
      ElMessage.warning('当前状态不能发言了，刷新看看')
      await loadDetail()
    }
  } finally {
    sending.value = false
  }
}

async function doJoin(): Promise<void> {
  joining.value = true
  try {
    await joinConsultation(id)
    // 后端没有「按医生查进行中问诊」的接口（/mine 是患者专属，doctor-queue 只回 WAITING），
    // 所以接诊之后要靠本地记一笔，否则刷新页面就再也找不回这条问诊了。
    if (detail.value) {
      doctorConsultations.remember({
        id,
        patientId: detail.value.patientId,
        chiefComplaint: detail.value.chiefComplaint,
        joinedAt: new Date().toISOString(),
      })
    }
    ElMessage.success('已接诊')
    await loadDetail()
    void loadSide()
  } catch {
    // 重复接诊是 409，别的医生接是 403 —— 都由拦截器提示过
  } finally {
    joining.value = false
  }
}
</script>

<template>
  <div class="page">
    <h2 class="page-title">问诊 #{{ id }}</h2>

    <el-card v-if="detail" class="card-gap">
      <div class="meta-row">
        <el-tag :type="labelOf(CONSULTATION_STATUS, detail.status).type">
          {{ labelOf(CONSULTATION_STATUS, detail.status).label }}
        </el-tag>
        <span>患者 #{{ detail.patientId }}</span>
        <span>医生 #{{ detail.doctorId }}</span>
        <span class="muted">发起于 {{ formatFull(detail.createdAt) }}</span>
      </div>
      <p class="complaint"><strong>主诉：</strong>{{ detail.chiefComplaint }}</p>

      <div class="actions">
        <el-button v-if="canJoin" type="primary" :loading="joining" @click="doJoin">
          接诊
        </el-button>
        <el-button v-if="canPrescribe" type="primary" @click="router.push(`/doctor/prescribe/${id}`)">
          开具处方
        </el-button>
        <el-button
          v-if="isDoctor && detail.status === 'IN_PROGRESS'"
          @click="router.push(`/doctor/prescribe/${id}`)"
        >
          查看处方
        </el-button>
        <span v-if="isDoctor && detail.status === 'WAITING'" class="muted">
          接诊后患者才能收到你的消息
        </span>
      </div>
    </el-card>

    <el-card v-loading="loading" class="card-gap">
      <template #header>对话</template>

      <div ref="listRef" class="messages">
        <p v-if="messages.length === 0" class="muted">还没有消息</p>
        <div
          v-for="message in messages"
          :key="message.id"
          class="bubble-row"
          :class="{ mine: isMine(message) }"
        >
          <div class="bubble">
            <div>{{ message.content }}</div>
            <div class="bubble-meta">
              {{ message.senderRole === 'PATIENT' ? '患者' : '医生' }}
              · {{ formatTime(message.createdAt) }}
            </div>
          </div>
        </div>
      </div>

      <div class="composer">
        <el-input
          v-model="draft"
          type="textarea"
          :rows="2"
          maxlength="4000"
          :disabled="!canSpeak"
          :placeholder="canSpeak ? '输入消息，回车发送' : '当前状态不能发言'"
          @keyup.enter.exact.prevent="send"
        />
        <el-button
          type="primary"
          :loading="sending"
          :disabled="!canSpeak || !draft.trim()"
          @click="send"
        >
          发送
        </el-button>
      </div>
      <p class="muted composer-hint">
        消息约 3 秒内出现（轮询）。连发十几条会撞限流（突发 20 条 + 之后 10/s），那是正常反馈。
      </p>
    </el-card>

    <el-card v-if="prescriptions.length > 0" class="card-gap">
      <template #header>本次问诊的处方</template>
      <el-table :data="prescriptions" border>
        <el-table-column prop="prescriptionNo" label="处方号" width="200" />
        <el-table-column label="状态" width="110">
          <template #default="{ row }">
            <el-tag :type="labelOf(PRESCRIPTION_STATUS, row.status).type">
              {{ labelOf(PRESCRIPTION_STATUS, row.status).label }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="风险" width="110">
          <template #default="{ row }">
            <el-tag v-if="row.riskLevel" :type="labelOf(RISK_LEVEL, row.riskLevel).type">
              {{ labelOf(RISK_LEVEL, row.riskLevel).label }}
            </el-tag>
            <span v-else class="muted">-</span>
          </template>
        </el-table-column>
        <el-table-column prop="reviewSummary" label="审方结论" show-overflow-tooltip />
      </el-table>
    </el-card>

    <el-card>
      <el-collapse>
        <el-collapse-item :title="`事件时间线（${events.length}）`">
          <el-timeline>
            <el-timeline-item
              v-for="event in events"
              :key="event.id"
              :timestamp="formatFull(event.occurredAt)"
            >
              <strong>#{{ event.seq }} {{ EVENT_TYPE[event.eventType] ?? event.eventType }}</strong>
              <pre v-if="event.payload" class="timeline-payload">{{
                JSON.stringify(event.payload, null, 2)
              }}</pre>
            </el-timeline-item>
          </el-timeline>
          <p v-if="events.length === 0" class="muted">没有事件</p>
        </el-collapse-item>
      </el-collapse>
    </el-card>
  </div>
</template>

<style scoped>
.meta-row {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 12px;
}

.complaint {
  margin: 12px 0 0;
}

.actions {
  display: flex;
  align-items: center;
  gap: 12px;
  margin-top: 12px;
}

.messages {
  height: 380px;
  overflow-y: auto;
  padding: 4px;
}

.composer {
  display: flex;
  gap: 12px;
  margin-top: 12px;
}

.composer :deep(.el-textarea) {
  flex: 1;
}

.composer-hint {
  margin: 8px 0 0;
  font-size: 12px;
}
</style>
