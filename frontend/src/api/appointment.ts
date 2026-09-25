import { get, post } from './client'
import type { AppointmentView } from '@/types/api'

/**
 * 挂号。
 *
 * `Idempotency-Key` 由调用方生成并**在重试时保持不变** —— 后端靠它把重复提交折叠成
 * 同一次挂号。注意它与限流是两件事：连点 6 次会先撞 429（突发 5 次），
 * 就算没撞上限流，重复提交也是靠这个头去重的。
 *
 * 成功后拿到的是 `PENDING_PAYMENT` + `expiresAt`：号源只保留 15 分钟，
 * 到点会被 XXL-Job 回收成 EXPIRED 并把号放回去。
 */
export function book(scheduleId: number, idempotencyKey: string) {
  return post<AppointmentView>('/appointments', { scheduleId }, {
    headers: { 'Idempotency-Key': idempotencyKey },
  })
}

/** 我的挂号单。 */
export function myAppointments() {
  return get<AppointmentView[]>('/appointments/mine')
}

export function getAppointment(id: number) {
  return get<AppointmentView>(`/appointments/${id}`)
}

/** 付款。幂等：已付款的单再付一次仍返回成功，不会报错。 */
export function pay(id: number) {
  return post<AppointmentView>(`/appointments/${id}/pay`)
}

/** 取消。PENDING_PAYMENT 与 BOOKED 都能取消，之后的状态不行（409 / 1005）。 */
export function cancel(id: number) {
  return post<AppointmentView>(`/appointments/${id}/cancel`)
}
