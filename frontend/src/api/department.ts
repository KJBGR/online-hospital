import { get } from './client'
import type { DepartmentView } from '@/types/api'

/**
 * 科室列表。
 *
 * 这个接口是为「前端不写死科室 id」而存在的：`department` 表的种子 INSERT 不含 id
 * （自增），纯按迁移建出来的库是 1..4，开发库是 5 起 —— 写死 id 换个库就指错科室。
 * 而 `GET /api/schedules` 的 `departmentId` 是必填参数，所以患者的第一步
 * （选科室看排班）必须先从这儿拿到真实 id。
 */
export function listDepartments() {
  return get<DepartmentView[]>('/departments')
}
