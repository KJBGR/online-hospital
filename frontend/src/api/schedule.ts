import { get } from './client'
import type { ScheduleView } from '@/types/api'

export interface ScheduleQuery {
  departmentId: number
  /** YYYY-MM-DD */
  from: string
  /** 1..31，后端会夹这个范围 */
  days: number
}

/** 按科室 + 日期区间查排班。返回裸数组，不是分页信封。 */
export function listSchedules(query: ScheduleQuery) {
  return get<ScheduleView[]>('/schedules', { params: query })
}

export function getSchedule(id: number) {
  return get<ScheduleView>(`/schedules/${id}`)
}
