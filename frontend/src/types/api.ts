/**
 * 后端 HTTP 契约的 TypeScript 映射。
 *
 * 字段名逐字抄自各 controller 里的 record 定义 —— 抄错在这里是编译错误，
 * 而在运行期只是一个 undefined，那是最难查的一类问题。
 */

/** 后端统一信封：com.onlinehospital.common.Result */
export interface Result<T> {
  code: number
  message: string
  data: T
}

/** com.onlinehospital.common.PageView。**page 从 0 开始**，不是 1。 */
export interface PageView<T> {
  items: T[]
  page: number
  size: number
  total: number
  totalPages: number
}

/**
 * 后端的 LocalDateTime 序列化成 `"2026-09-24T10:15:30"`，**没有时区后缀**；
 * LocalDate 是 `"2026-09-24"`。它们都不是 `Date`，别整个传进 `new Date()`。
 * 格式化与倒计时一律走 `@/utils/datetime`。
 */
export type LocalDateTime = string
export type LocalDate = string

// ---------------------------------------------------------------- 枚举
// 取值抄自 com.onlinehospital.domain.enums，顺序与后端一致。

export type UserRole = 'PATIENT' | 'DOCTOR' | 'PHARMACIST' | 'ADMIN'

export type DoctorTitle = 'RESIDENT' | 'ATTENDING' | 'ASSOCIATE_CHIEF' | 'CHIEF'

export type AppointmentStatus =
  | 'PENDING_PAYMENT'
  | 'BOOKED'
  | 'CONSULTING'
  | 'COMPLETED'
  | 'CANCELLED'
  | 'EXPIRED'

export type ConsultationStatus =
  | 'CREATED'
  | 'WAITING'
  | 'IN_PROGRESS'
  | 'PENDING_REVIEW'
  | 'FINISHED'
  | 'CANCELLED'

export type PrescriptionStatus = 'DRAFT' | 'PENDING_REVIEW' | 'APPROVED' | 'REJECTED' | 'DISPENSED'

export type ScheduleStatus = 'OPEN' | 'CLOSED' | 'FULL'

/**
 * 审方各维度的结论。
 *
 * `ERROR` 与 `SKIPPED` **都不代表通过**，也都不代表不通过 —— 它们是「没审出结论」的两种
 * 不同来历（跑挂了 / 按设计没跑）。界面必须把这两者单独显示，不能合并进 PASS，
 * 也不能显示成「已转人工」：SKIPPED 对聚合结论没有任何影响（见 ReviewAggregator 的注释），
 * 默认配置下一张干净处方就是 APPROVED。
 */
export type ReviewVerdict = 'PASS' | 'WARN' | 'BLOCK' | 'ERROR' | 'SKIPPED'

export type ReviewDimension = 'INTERACTION' | 'DOSAGE' | 'INDICATION' | 'SEMANTIC'

export type RiskLevel = 'NONE' | 'LOW' | 'MEDIUM' | 'HIGH' | 'BLOCK'

export type MessageContentType = 'TEXT' | 'IMAGE' | 'SYSTEM'

export type ConsultationEventType =
  | 'CREATED'
  | 'ASSIGNED'
  | 'DOCTOR_JOINED'
  | 'MESSAGE_SENT'
  | 'PRESCRIPTION_ISSUED'
  | 'REVIEW_DONE'
  | 'FINISHED'
  | 'CANCELLED'

export type NotificationCategory = 'CONSULTATION' | 'PRESCRIPTION'

export type InteractionSeverity = 'MINOR' | 'MODERATE' | 'MAJOR' | 'CONTRAINDICATED'

// ---------------------------------------------------------------- 认证

/** AuthService.Profile。药师/患者没有 departmentId 与 title，是 null。 */
export interface Profile {
  userId: number
  username: string
  realName: string
  role: UserRole
  departmentId: number | null
  title: DoctorTitle | null
}

/** AuthService.LoginResult。没有 refresh token，也没有注销接口。 */
export interface LoginResult {
  token: string
  expiresInSeconds: number
  profile: Profile
}

export interface LoginRequest {
  username: string
  password: string
}

/** 注册**没有 role 字段**：服务端写死 PATIENT。 */
export interface RegisterRequest {
  username: string
  password: string
  realName: string
  phone: string
}

// ---------------------------------------------------------------- 科室与排班

export interface DepartmentView {
  id: number
  code: string
  name: string
}

export interface ScheduleView {
  id: number
  doctorId: number
  departmentId: number
  workDate: LocalDate
  period: 'AM' | 'PM'
  totalSlots: number
  remainingSlots: number
  status: ScheduleStatus
}

// ---------------------------------------------------------------- 挂号

export interface AppointmentView {
  id: number
  scheduleId: number
  patientId: number
  doctorId: number
  seqNo: number
  status: AppointmentStatus
  /** 仅 PENDING_PAYMENT 有意义，是这段号源保留的截止时刻 */
  expiresAt: LocalDateTime
  createdAt: LocalDateTime
}

// ---------------------------------------------------------------- 问诊

export interface ConsultationView {
  id: number
  appointmentId: number
  patientId: number
  doctorId: number
  departmentId: number
  status: ConsultationStatus
  chiefComplaint: string
  lastSeq: number
  startedAt: LocalDateTime | null
  finishedAt: LocalDateTime | null
  createdAt: LocalDateTime
}

export interface MessageView {
  id: number
  senderId: number
  senderRole: UserRole
  contentType: MessageContentType
  content: string
  createdAt: LocalDateTime
}

export interface EventView {
  id: number
  seq: number
  eventType: ConsultationEventType
  payload: Record<string, unknown> | null
  actorId: number | null
  actorRole: UserRole | null
  occurredAt: LocalDateTime
}

export interface TransitionView {
  consultationId: number
  from: ConsultationStatus
  to: ConsultationStatus
  eventType: ConsultationEventType
  seq: number
  changedStatus: boolean
}

// ---------------------------------------------------------------- 处方与审方

export interface PrescriptionView {
  id: number
  consultationId: number
  doctorId: number
  patientId: number
  prescriptionNo: string
  status: PrescriptionStatus
  riskLevel: RiskLevel | null
  reviewSummary: string | null
  createdAt: LocalDateTime
  updatedAt: LocalDateTime
}

export interface ItemView {
  id: number
  drugId: number
  dosage: number
  dosageUnit: string
  frequency: string
  timesPerDay: number
  durationDays: number
  route: string
  quantity: number
}

/**
 * 单个维度的审方结论。
 *
 * `detail` 里每个维度的键**各不相同**，必须按 dimension 分别渲染：
 *  - INTERACTION: direct / depth / fromDrugName / toDrugName / severity / mechanism / description
 *  - DOSAGE:      drugName / dosage / dailyDose / maxDailyDose / ratio，或 {note}
 *  - INDICATION:  drugName / keyword / complaint / verdict，或 {note}
 *  - SEMANTIC:    verdict / reason / model，ERROR 是 {error}，SKIPPED 是 {skipped}
 */
export interface DimensionView {
  dimension: ReviewDimension
  verdict: ReviewVerdict
  score: number
  detail: Record<string, unknown>[]
  latencyMs: number
}

export interface ReviewView {
  prescriptionId: number
  status: PrescriptionStatus
  riskLevel: RiskLevel | null
  summary: string
  /** 顺序不保证（后端断言用的是 containsExactlyInAnyOrder），按 dimension 取，别按下标 */
  dimensions: DimensionView[]
  totalLatencyMs: number
  statusChanged: boolean
}

export interface PrescriptionDetailView {
  prescription: PrescriptionView
  items: ItemView[]
}

/** 开方响应：处方 + 这一次的审方结论。审方是同步跑完的，不需要轮询。 */
export interface IssueView {
  prescription: PrescriptionView
  review: ReviewView
  items: ItemView[]
}

export interface ItemRequest {
  drugId: number
  dosage: number
  dosageUnit: string
  frequency: string
  timesPerDay: number
  durationDays: number
  route: string
  quantity: number
}

export interface IssueRequest {
  consultationId: number
  items: ItemRequest[]
}

// ---------------------------------------------------------------- 药品

export interface DrugView {
  id: number
  code: string
  name: string
  genericName: string
  category: string
  spec: string
  maxDailyDose: number | null
  doseUnit: string | null
  rxOnly: boolean | null
}

export interface CandidateView {
  drugId: number
  name: string
  genericName: string
  spec: string
}

// ---------------------------------------------------------------- 通知

export interface NotificationView {
  id: number
  category: NotificationCategory
  eventType: ConsultationEventType
  title: string
  content: string
  targetType: string | null
  targetId: number | null
  read: boolean
  createdAt: LocalDateTime
}

export interface UnreadCountView {
  count: number
}

// ---------------------------------------------------------------- 分诊

/**
 * 结论的来源。**它回答的是「这个结论该不该信」，不是「谁更准」**：
 * `RULE` = 命中关键词表（人写死的，零模型调用，同一句话永远同一个答案）；
 * `LLM` = 规则表没覆盖、由模型从现有科室里挑的；
 * `NONE` = 没得出结论（规则表没覆盖，且模型不可用或没启用）。这是正常结果，不是错误。
 */
export type TriageMatchedBy = 'RULE' | 'LLM' | 'NONE'

/** com.onlinehospital.controller.TriageController.DoctorPick */
export interface TriageDoctorPick {
  doctorId: number
  /** 医生档案与账号对不上时为 null，按挂号页现在的样子显示成「医生 #id」 */
  realName: string | null
  /** 最早有号的那天 */
  earliestDate: LocalDate
  /** **窗口内可约余量的合计**，不是某一天的余量 —— 与 earliestDate 回答的是两个问题 */
  availableSlots: number
}

/** com.onlinehospital.controller.TriageController.TriageSuggestion */
export interface TriageSuggestion {
  /** 回显原始自述 */
  symptom: string
  matchedBy: TriageMatchedBy
  /** 只在 matchedBy === 'LLM' 时有意义：规则命中的结果不进缓存 */
  cached: boolean
  /** 没匹配到时为 null */
  department: DepartmentView | null
  /** 可以直接展示给患者的解释：命中的关键词 / 模型的理由 / 没匹配到的原因 */
  note: string
  doctors: TriageDoctorPick[]
}
