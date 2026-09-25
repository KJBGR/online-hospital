/**
 * 后端枚举 → 界面文案。
 *
 * 全部集中在这里，是为了让「后端加了一个状态而前端没跟上」这件事只在一个地方暴露：
 * 每张表都是 `Record<枚举, …>`，后端新增取值时 TypeScript 会直接报缺键。
 */
import type {
  AppointmentStatus,
  ConsultationEventType,
  ConsultationStatus,
  DoctorTitle,
  PrescriptionStatus,
  ReviewDimension,
  ReviewVerdict,
  RiskLevel,
  ScheduleStatus,
  UserRole,
} from '@/types/api'

/** el-tag 的 type。空串是 el-tag 的默认样式。 */
export type TagType = '' | 'primary' | 'success' | 'info' | 'warning' | 'danger'

export interface Label {
  label: string
  type: TagType
}

export const ROLE_LABEL: Record<UserRole, string> = {
  PATIENT: '患者',
  DOCTOR: '医生',
  PHARMACIST: '药师',
  ADMIN: '管理员',
}

export const TITLE_LABEL: Record<DoctorTitle, string> = {
  RESIDENT: '住院医师',
  ATTENDING: '主治医师',
  ASSOCIATE_CHIEF: '副主任医师',
  CHIEF: '主任医师',
}

export const APPOINTMENT_STATUS: Record<AppointmentStatus, Label> = {
  PENDING_PAYMENT: { label: '待付款', type: 'warning' },
  BOOKED: { label: '已预约', type: 'success' },
  CONSULTING: { label: '问诊中', type: 'primary' },
  COMPLETED: { label: '已完成', type: 'info' },
  CANCELLED: { label: '已取消', type: 'info' },
  EXPIRED: { label: '已超时', type: 'danger' },
}

export const CONSULTATION_STATUS: Record<ConsultationStatus, Label> = {
  CREATED: { label: '已创建', type: 'info' },
  WAITING: { label: '待接诊', type: 'warning' },
  IN_PROGRESS: { label: '问诊中', type: 'primary' },
  PENDING_REVIEW: { label: '待审方', type: 'warning' },
  FINISHED: { label: '已结束', type: 'success' },
  CANCELLED: { label: '已取消', type: 'info' },
}

export const PRESCRIPTION_STATUS: Record<PrescriptionStatus, Label> = {
  DRAFT: { label: '草稿', type: 'info' },
  PENDING_REVIEW: { label: '待审', type: 'warning' },
  APPROVED: { label: '已通过', type: 'success' },
  REJECTED: { label: '已驳回', type: 'danger' },
  DISPENSED: { label: '已发药', type: 'success' },
}

export const SCHEDULE_STATUS: Record<ScheduleStatus, Label> = {
  OPEN: { label: '可预约', type: 'success' },
  CLOSED: { label: '已停诊', type: 'info' },
  FULL: { label: '已满', type: 'warning' },
}

/**
 * 各维度结论。
 *
 * ERROR 与 SKIPPED 是两个不同的事实，文案必须分开：
 * 「执行失败」是这次没审出来（可重跑），「未运行」是按设计没跑（配置关掉了）。
 * 两者都不是「通过」，所以都不是绿色。
 */
export const VERDICT: Record<ReviewVerdict, Label> = {
  PASS: { label: '通过', type: 'success' },
  WARN: { label: '警告', type: 'warning' },
  BLOCK: { label: '阻断', type: 'danger' },
  ERROR: { label: '执行失败', type: 'danger' },
  SKIPPED: { label: '未运行', type: 'info' },
}

export const RISK_LEVEL: Record<RiskLevel, Label> = {
  NONE: { label: '无风险', type: 'success' },
  LOW: { label: '低风险', type: 'info' },
  MEDIUM: { label: '中风险', type: 'warning' },
  HIGH: { label: '高风险', type: 'danger' },
  BLOCK: { label: '阻断', type: 'danger' },
}

export const DIMENSION: Record<ReviewDimension, string> = {
  INTERACTION: '药物相互作用',
  DOSAGE: '剂量',
  INDICATION: '适应症',
  SEMANTIC: '语义审方',
}

export const EVENT_TYPE: Record<ConsultationEventType, string> = {
  CREATED: '创建问诊',
  ASSIGNED: '分配医生',
  DOCTOR_JOINED: '医生接诊',
  MESSAGE_SENT: '发送消息',
  PRESCRIPTION_ISSUED: '开具处方',
  REVIEW_DONE: '审方完成',
  FINISHED: '问诊结束',
  CANCELLED: '取消问诊',
}

/** 兜底：后端加了新取值而前端还没跟上时，显示原值而不是空白。 */
export function labelOf<T extends string>(
  table: Record<T, Label>,
  key: T | null | undefined,
): Label {
  if (!key) return { label: '-', type: 'info' }
  return table[key] ?? { label: key, type: 'info' }
}
