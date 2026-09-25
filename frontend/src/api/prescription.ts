import { get, post } from './client'
import type {
  IssueRequest,
  IssueView,
  PrescriptionDetailView,
  PrescriptionView,
  ReviewView,
} from '@/types/api'

/**
 * 医生开方。
 *
 * 明细随请求体一次给全。**审方在同一个请求里同步跑完**，所以响应里的 `review`
 * 就是这次的审方结论 —— 不需要再发一次「查审方结果」的请求。
 *
 * 限流：突发 5 次 + 之后 0.5/s。
 */
export function issue(body: IssueRequest) {
  return post<IssueView>('/prescriptions', body)
}

/** 药师的待审队列：只含 `PENDING_REVIEW`，按 createdAt 升序。 */
export function pendingPrescriptions() {
  return get<PrescriptionView[]>('/prescriptions/pending')
}

export function getPrescription(id: number) {
  return get<PrescriptionDetailView>(`/prescriptions/${id}`)
}

/**
 * 重跑审方。只在 `PENDING_REVIEW` 时可用 —— 这正是「某个维度 ERROR 了」留下的状态，
 * 重跑是为了让那个维度有机会成功。语义维（走模型的那维）在默认配置下是 SKIPPED，不是 ERROR。
 */
export function reviewPrescription(id: number) {
  return post<ReviewView>(`/prescriptions/${id}/review`)
}

/** 发药。只允许从 `APPROVED` 走，否则 409 / 1007（处方未过审）。 */
export function dispense(id: number) {
  return post<PrescriptionDetailView>(`/prescriptions/${id}/dispense`)
}

/** 某次问诊的处方历史（含被驳回的）。 */
export function prescriptionsOfConsultation(consultationId: number) {
  return get<PrescriptionView[]>(`/prescriptions/consultation/${consultationId}`)
}
