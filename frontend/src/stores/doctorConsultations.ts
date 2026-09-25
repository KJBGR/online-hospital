import { ref } from 'vue'
import { defineStore } from 'pinia'

const KEY = 'oh.doctor.consultations'

export interface DoctorConsultationRef {
  id: number
  patientId: number
  chiefComplaint: string
  /** ISO 时刻（浏览器本地），只用于排序，不参与任何业务判断 */
  joinedAt: string
}

function read(): DoctorConsultationRef[] {
  const raw = localStorage.getItem(KEY)
  if (!raw) return []
  try {
    const parsed = JSON.parse(raw) as DoctorConsultationRef[]
    return Array.isArray(parsed) ? parsed : []
  } catch {
    localStorage.removeItem(KEY)
    return []
  }
}

/**
 * 医生「我接诊过的问诊」的**本地**记录。
 *
 * 这是一个绕不过去的补丁，成因在两个后端接口的缺口上：
 *
 *  - `GET /api/consultations/mine` 是 `@RequireRole(PATIENT)`，医生调不了；
 *  - `GET /api/consultations/doctor-queue` **只回 `WAITING`**，接诊之后这条就从中消失了。
 *
 * 于是医生接诊完一刷新，界面上就再也找不到这条问诊 —— 只能靠 `GET /{id}` 直达，
 * 而那个 id 得有人记着。记在这儿。
 *
 * 它**不是**真相来源：状态一律以每次打开时拉到的接口为准，这里只维护一份「我点过哪些 id」。
 * 后端要是哪天补了「按医生查问诊」的接口，这个 store 整个删掉即可。
 */
export const useDoctorConsultationsStore = defineStore('doctorConsultations', () => {
  const list = ref<DoctorConsultationRef[]>(read())

  function persist(): void {
    localStorage.setItem(KEY, JSON.stringify(list.value))
  }

  function remember(entry: DoctorConsultationRef): void {
    const rest = list.value.filter((item) => item.id !== entry.id)
    // 最近接诊的排最前
    list.value = [entry, ...rest]
    persist()
  }

  function forget(id: number): void {
    list.value = list.value.filter((item) => item.id !== id)
    persist()
  }

  return { list, remember, forget }
})
