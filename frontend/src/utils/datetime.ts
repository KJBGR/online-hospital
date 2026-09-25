/**
 * 时间处理。
 *
 * 后端的 LocalDateTime 序列化成 `"2026-09-24T10:15:30"` —— **没有时区后缀**。
 * 直接用 `new Date(str)` 有两个不同的问题：
 *
 *  1. `new Date("2026-09-24T10:15:30")` 在 ES 规范里被当作**本地时间**解析
 *     （带 `T` 且无偏移的形态走的是本地时间分支）。服务端给的是 +08:00 的墙上时间，
 *     所以在非 +08:00 的机器上，显示出来的时刻会整体偏掉。
 *  2. 它会把「日期字符串」变成一个 Date 对象，而倒计时需要的是与当前时刻的真差值 ——
 *     这一步必须显式声明「这是 +08:00 的几点」才有意义。
 *
 * 所以：**格式化只用字符串切分**（不涉及时区），**只有算倒计时才转 Date 并显式带上 +08:00**。
 */

/** 服务端时区。application.yml 的 jackson time-zone 与 docker-compose 给 MySQL 的 TZ 都是 +08:00。 */
const SERVER_UTC_OFFSET = '+08:00'

/** 把服务端时间戳解释成绝对时刻。仅在需要做时间运算（倒计时）时使用。 */
export function toInstant(value: string): Date {
  // 已经带偏移或 Z 的形态不要重复追加
  if (/([+-]\d{2}:\d{2}|Z)$/.test(value)) return new Date(value)
  return new Date(`${value}${SERVER_UTC_OFFSET}`)
}

function parts(value: string): { date: string; time: string } {
  const [date = '', time = ''] = value.split('T')
  return { date, time }
}

/** `2026-09-24T10:15:30` → `09-24 10:15` */
export function formatDateTime(value?: string | null): string {
  if (!value) return '-'
  const { date, time } = parts(value)
  return `${date.slice(5)} ${time.slice(0, 5)}`
}

/** `2026-09-24T10:15:30` → `2026-09-24 10:15:30` */
export function formatFull(value?: string | null): string {
  if (!value) return '-'
  return `${parts(value).date} ${parts(value).time}`
}

/** `2026-09-24T10:15:30` → `10:15` */
export function formatTime(value?: string | null): string {
  if (!value) return '-'
  return parts(value).time.slice(0, 5)
}

/** `2026-09-24T10:15:30` → `2026-09-24` */
export function formatDate(value?: string | null): string {
  if (!value) return '-'
  return parts(value).date
}

/** 给 `today` 加 n 天，返回 `YYYY-MM-DD`。排班查询的日期区间用它。 */
export function addDays(date: Date, days: number): string {
  const shifted = new Date(date.getTime() + days * 86_400_000)
  const month = `${shifted.getMonth() + 1}`.padStart(2, '0')
  const day = `${shifted.getDate()}`.padStart(2, '0')
  return `${shifted.getFullYear()}-${month}-${day}`
}

export interface Countdown {
  expired: boolean
  text: string
}

/**
 * 到 `expiresAt` 还剩多久。
 *
 * 后端给的是「号源保留到几点」，到点会被 XXL-Job 回收成 EXPIRED。
 * 界面上这个倒计时只是提示，**不能当成「到点自动改状态」的依据** ——
 * 真正的状态以刷新后的接口返回为准。
 */
export function countdown(expiresAt: string, now: number = Date.now()): Countdown {
  const remainMs = toInstant(expiresAt).getTime() - now
  if (remainMs <= 0) return { expired: true, text: '已超时' }
  const totalSeconds = Math.floor(remainMs / 1000)
  const minutes = Math.floor(totalSeconds / 60)
  const seconds = totalSeconds % 60
  return {
    expired: false,
    text: `${minutes}:${`${seconds}`.padStart(2, '0')}`,
  }
}
