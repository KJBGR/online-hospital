import { get } from './client'
import type { TriageSuggestion } from '@/types/api'

/**
 * 分诊：一段症状自述 → 推荐科室 + 该科室可约的医生。
 *
 * 用 GET 而不是 POST：语义上它是一次查询，症状就是查询条件。代价是症状长度受 URL 限制，
 * 所以后端把自述卡在 200 字（分诊要的是「胸闷心慌两天」这种短语，不是完整病历）。
 *
 * **它不建任何东西**：不挂号、不创建问诊。这里返回的科室与医生只是一个推荐，
 * 患者仍然要在挂号页自己选定医生。所以「没匹配到」是正常结果，
 * 调用方不该因为 `matchedBy === 'NONE'` 就当出错处理。
 */
export function suggestDepartment(symptom: string) {
  return get<TriageSuggestion>('/triage/suggestion', { params: { symptom } })
}
