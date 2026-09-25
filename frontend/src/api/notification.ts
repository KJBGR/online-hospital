import { get, post } from './client'
import type { NotificationView, PageView, UnreadCountView } from '@/types/api'

/**
 * 未读数。单独有这么个接口，是为了让角标不必把通知列表翻一遍。
 *
 * 通知是 Kafka 异步写库的（没有 WebSocket/SSE），所以只能轮询 ——
 * 角标每 30 秒拉一次就够，别把它做成实时承诺。
 */
export function unreadCount() {
  return get<UnreadCountView>('/notifications/unread-count')
}

/** `unreadOnly` 默认 false：收件箱默认展示全部，只看未读是一次显式筛选。 */
export function listNotifications(
  params: { unreadOnly?: boolean; page?: number; size?: number } = {},
) {
  return get<PageView<NotificationView>>('/notifications', { params })
}

/** 标记已读。幂等，重复调用也返回成功。 */
export function markRead(id: number) {
  return post<void>(`/notifications/${id}/read`)
}
