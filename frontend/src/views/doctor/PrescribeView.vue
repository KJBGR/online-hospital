<script setup lang="ts">
import { onMounted, reactive, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { getConsultation } from '@/api/consultation'
import { issue } from '@/api/prescription'
import { searchDrugs } from '@/api/drug'
import { ApiError } from '@/api/client'
import ReviewPanel from '@/components/ReviewPanel.vue'
import { CONSULTATION_STATUS, labelOf } from '@/utils/labels'
import type { ConsultationView, DrugView, IssueView, ItemRequest } from '@/types/api'

const route = useRoute()
const router = useRouter()
const consultationId = Number(route.params.consultationId)

const consultation = ref<ConsultationView | null>(null)
const submitting = ref(false)
const result = ref<IssueView | null>(null)

interface Row extends ItemRequest {
  /** 仅供界面显示与 v-for 的 key —— 请求体里不带它 */
  key: number
  drugName: string
}

let rowSeq = 0
const items = reactive<Row[]>([])

const picker = reactive({
  visible: false,
  keyword: '',
  options: [] as DrugView[],
  loading: false,
})

onMounted(async () => {
  try {
    consultation.value = await getConsultation(consultationId)
  } catch {
    consultation.value = null
  }
})

/** 药品检索走接口，不写死任何 id。keyword 为空时后端返回全部（分页）。 */
async function search(keyword: string): Promise<void> {
  picker.loading = true
  try {
    const page = await searchDrugs({ keyword, page: 0, size: 20 })
    picker.options = page.items
  } catch {
    picker.options = []
  } finally {
    picker.loading = false
  }
}

function openPicker(): void {
  picker.keyword = ''
  picker.visible = true
  void search('')
}

function addDrug(drug: DrugView): void {
  if (items.some((item) => item.drugId === drug.id)) {
    ElMessage.warning('这张处方里已经有这个药了')
    return
  }
  rowSeq += 1
  items.push({
    key: rowSeq,
    drugId: drug.id,
    drugName: drug.name,
    dosage: 1,
    // 单次剂量单位与给药途径都给一个可改的默认值，避免医生面对空表单
    dosageUnit: drug.doseUnit ?? 'mg',
    frequency: 'tid',
    timesPerDay: 3,
    durationDays: 3,
    route: '口服',
    quantity: 1,
  })
  picker.visible = false
}

function removeRow(key: number): void {
  const index = items.findIndex((item) => item.key === key)
  if (index >= 0) items.splice(index, 1)
}

async function submit(): Promise<void> {
  if (items.length === 0) {
    ElMessage.warning('至少加一个药品')
    return
  }

  submitting.value = true
  try {
    // 明细随请求体一次给全，没有「先建空处方再逐条加药」的两段式：
    // 审方是对整张方子跑的，中间态会被别的路径读到一个看起来正常的错误结论。
    result.value = await issue({
      consultationId,
      items: items.map(({ drugId, dosage, dosageUnit, frequency, timesPerDay, durationDays, route: routeValue, quantity }) => ({
        drugId,
        dosage,
        dosageUnit,
        frequency,
        timesPerDay,
        durationDays,
        route: routeValue,
        quantity,
      })),
    })
    ElMessage.success('处方已提交，审方在同一个请求里已经跑完')
  } catch (error) {
    if (error instanceof ApiError && error.code === 1005) {
      ElMessage.warning('这次问诊当前状态不能开方')
    }
  } finally {
    submitting.value = false
  }
}
</script>

<template>
  <div class="page">
    <h2 class="page-title">开具处方 · 问诊 #{{ consultationId }}</h2>

    <el-card v-if="consultation" class="card-gap">
      <div class="meta-row">
        <el-tag :type="labelOf(CONSULTATION_STATUS, consultation.status).type">
          {{ labelOf(CONSULTATION_STATUS, consultation.status).label }}
        </el-tag>
        <span>患者 #{{ consultation.patientId }}</span>
      </div>
      <p class="complaint"><strong>主诉：</strong>{{ consultation.chiefComplaint }}</p>
      <el-alert
        v-if="consultation.status !== 'IN_PROGRESS'"
        class="card-gap"
        type="warning"
        :closable="false"
        show-icon
        title="当前状态不是「问诊中」"
        description="只有 IN_PROGRESS 的问诊能开方，提交会拿到 409。"
      />
    </el-card>

    <!-- 开完方之后只展示结论，不再展示可编辑的表单：改方子是重新提交一张，
         而不是改这一张 —— REJECTED 也不是终态，但要按新处方送审。 -->
    <el-card v-if="result" class="card-gap">
      <template #header>
        审方结论 · 处方号 {{ result.prescription.prescriptionNo }}
      </template>
      <ReviewPanel :review="result.review" />
      <div class="page-toolbar" style="margin-top: 16px">
        <el-button @click="router.push(`/consultations/${consultationId}`)">回到问诊</el-button>
        <el-button type="primary" @click="router.push('/doctor/queue')">回到队列</el-button>
        <el-button
          v-if="result.review.status === 'REJECTED'"
          @click="((result = null), (items.splice(0, items.length)))"
        >
          重新开一张
        </el-button>
      </div>
    </el-card>

    <el-card v-else>
      <template #header>处方明细</template>

      <div class="page-toolbar">
        <el-button type="primary" @click="openPicker">添加药品</el-button>
        <span class="muted">共 {{ items.length }} 项</span>
      </div>

      <el-table :data="items" border>
        <el-table-column label="药品" width="200">
          <template #default="{ row }">{{ row.drugName }}</template>
        </el-table-column>
        <el-table-column label="单次剂量" width="180">
          <template #default="{ row }">
            <el-input v-model.number="row.dosage" type="number" size="small" />
          </template>
        </el-table-column>
        <el-table-column label="单位" width="110">
          <template #default="{ row }">
            <el-input v-model="row.dosageUnit" size="small" />
          </template>
        </el-table-column>
        <el-table-column label="频次" width="110">
          <template #default="{ row }">
            <el-input v-model="row.frequency" size="small" placeholder="tid" />
          </template>
        </el-table-column>
        <el-table-column label="次/日" width="100">
          <template #default="{ row }">
            <el-input v-model.number="row.timesPerDay" type="number" size="small" />
          </template>
        </el-table-column>
        <el-table-column label="天数" width="100">
          <template #default="{ row }">
            <el-input v-model.number="row.durationDays" type="number" size="small" />
          </template>
        </el-table-column>
        <el-table-column label="途径" width="110">
          <template #default="{ row }">
            <el-input v-model="row.route" size="small" />
          </template>
        </el-table-column>
        <el-table-column label="数量" width="100">
          <template #default="{ row }">
            <el-input v-model.number="row.quantity" type="number" size="small" />
          </template>
        </el-table-column>
        <el-table-column label="操作" width="90">
          <template #default="{ row }">
            <el-button link type="danger" @click="removeRow(row.key)">删除</el-button>
          </template>
        </el-table-column>
        <template #empty>还没有药品，点「添加药品」从药品库里选</template>
      </el-table>

      <div class="page-toolbar" style="margin-top: 16px">
        <el-button type="primary" :loading="submitting" @click="submit">提交并送审</el-button>
        <span class="muted">
          审方在提交的同一个请求里同步跑完 —— 提交后立刻能看到各维结论。
        </span>
      </div>
    </el-card>

    <el-dialog v-model="picker.visible" title="选择药品" width="640px">
      <el-input
        v-model="picker.keyword"
        placeholder="按名称/编码搜索，留空列出全部"
        clearable
        @keyup.enter="search(picker.keyword)"
        @clear="search('')"
      >
        <template #append>
          <el-button :loading="picker.loading" @click="search(picker.keyword)">搜索</el-button>
        </template>
      </el-input>

      <el-table
        v-loading="picker.loading"
        :data="picker.options"
        height="320"
        style="margin-top: 12px"
        @row-dblclick="addDrug"
      >
        <el-table-column prop="name" label="名称" width="180" />
        <el-table-column prop="spec" label="规格" width="140" />
        <el-table-column prop="category" label="类别" width="120" />
        <el-table-column label="日上限" width="120">
          <template #default="{ row }">
            {{ row.maxDailyDose ? `${row.maxDailyDose} ${row.doseUnit ?? ''}` : '-' }}
          </template>
        </el-table-column>
        <el-table-column label="操作" width="90">
          <template #default="{ row }">
            <el-button link type="primary" @click="addDrug(row)">选择</el-button>
          </template>
        </el-table-column>
      </el-table>
      <p class="muted">双击一行也能直接选中。</p>
    </el-dialog>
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
</style>
