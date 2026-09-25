import { get } from './client'
import type { DrugView, PageView } from '@/types/api'

/**
 * 药品检索。
 *
 * `keyword` 为空时返回**全部（分页）** —— 下拉框首次聚焦需要一份初始列表，
 * 所以别再写一个「无条件查询」的接口。
 *
 * 注意返回的是 `PageView`（分页信封），不是裸数组；`page` 从 0 开始。
 * 开方表单靠它拿 `drugId` —— 药品 id 同样不许写死。
 */
export function searchDrugs(params: { keyword?: string; page?: number; size?: number } = {}) {
  return get<PageView<DrugView>>('/drugs', { params })
}

export function getDrug(id: number) {
  return get<DrugView>(`/drugs/${id}`)
}
