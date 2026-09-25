import { get, post } from './client'
import type {
  ConsultationView,
  EventView,
  MessageContentType,
  MessageView,
  TransitionView,
} from '@/types/api'

/**
 * 发起问诊。只能对 `BOOKED` 的挂号单发起（`PENDING_PAYMENT` 会 409）。
 * 医生在创建时就已分配，所以拿到的是 `WAITING`（`CREATED` 是事务内的中间态，外部看不到）。
 */
export function createConsultation(body: { appointmentId: number; chiefComplaint: string }) {
  return post<ConsultationView>('/consultations', body)
}

/** 患者的问诊列表。**这个接口是 PATIENT 专属** —— 医生那边只有 doctor-queue。 */
export function myConsultations() {
  return get<ConsultationView[]>('/consultations/mine')
}

/** 医生的待接诊队列：**只含 `WAITING`**，按 createdAt 升序（最早的排最前）。 */
export function doctorQueue() {
  return get<ConsultationView[]>('/consultations/doctor-queue')
}

/** 详情。参与者（患者本人 / 接诊医生）与管理员可读。 */
export function getConsultation(id: number) {
  return get<ConsultationView>(`/consultations/${id}`)
}

/** 接诊。只有被分配的那位医生能接（别人 403），重复接诊 409。 */
export function joinConsultation(id: number) {
  return post<TransitionView>(`/consultations/${id}/join`)
}

export function cancelConsultation(id: number, reason?: string) {
  return post<TransitionView>(`/consultations/${id}/cancel`, { reason })
}

/** 事件时间线：append-only 的账本，顺序由 seq 保证。 */
export function timeline(id: number) {
  return get<EventView[]>(`/consultations/${id}/events`)
}

/**
 * 拉消息。
 *
 * `afterId` 是**排他的 id 游标**（`id > afterId`），用它做增量轮询 ——
 * 不用时间戳是因为同一毫秒内的多条消息按时间戳分页会漏。
 * 不传就是全量（首次进入会话时用）。
 */
export function listMessages(id: number, afterId?: number) {
  return get<MessageView[]>(`/consultations/${id}/messages`, {
    params: afterId === undefined ? {} : { afterId },
  })
}

/**
 * 发消息。只有 PATIENT 与 DOCTOR 能发（药师、管理员只读）。
 * 状态必须是 IN_PROGRESS 或 PENDING_REVIEW，否则 409。
 * `clientMsgId` 用于去重 —— 重发同一条要带上同一个值。
 */
export function sendMessage(
  id: number,
  body: { content: string; contentType: MessageContentType; clientMsgId: string },
) {
  return post<MessageView>(`/consultations/${id}/messages`, body)
}
