/**
 * HTTP 客户端：一个 axios 实例 + 一个拦截器。
 *
 * 两条后端事实决定了这里的形状：
 *
 * 1. **不存在「HTTP 200 但 code 非 0」这种形态**。GlobalExceptionHandler 把每个 ErrorCode
 *    映射到它自己的 HTTP 状态（`ResponseEntity.status(code.httpStatus())`），
 *    所以按 HTTP 状态分支就够，业务码只在「同为 409，但原因不同」时才需要看。
 * 2. **限流没有 `Retry-After` 头**，等待秒数只写在 `message` 里（「请求过于频繁，请 N 秒后重试」）。
 *    所以 429 只能把 message 原样给用户看，然后自己决定是不是 warning 级别。
 */
import axios, { AxiosError } from 'axios'
import type { AxiosRequestConfig } from 'axios'
import { ElMessage } from 'element-plus'
import type { Result } from '@/types/api'

const TOKEN_KEY = 'oh.token'

export function readToken(): string | null {
  return localStorage.getItem(TOKEN_KEY)
}

export function writeToken(token: string): void {
  localStorage.setItem(TOKEN_KEY, token)
}

export function clearToken(): void {
  localStorage.removeItem(TOKEN_KEY)
}

/**
 * 带上 HTTP 状态与后端业务码的错误。
 *
 * 业务码要单独留着：挂号的 409 有四种不同原因（1001 号源已满 / 1003 重复预约 /
 * 1004 已超时 / 1005 状态不允许），它们的处理方式不同，光看 HTTP 409 分不出来。
 */
export class ApiError extends Error {
  constructor(
    readonly httpStatus: number,
    readonly code: number,
    message: string,
  ) {
    super(message)
    this.name = 'ApiError'
  }
}

/**
 * 401 的收尾动作由外部注册，而不是在这里 import router/store。
 *
 * 那条 import 会成环（store 依赖 client，client 依赖 router，router 依赖 store），
 * ESM 下靠求值顺序侥幸能跑，但一旦哪天有人在模块顶层用到它就会变成一个
 * 「有时能跑」的 bug。这里只留一个钩子，接法在 main.ts。
 */
let onUnauthorized: (() => void) | null = null

export function setUnauthorizedHandler(handler: () => void): void {
  onUnauthorized = handler
}

/** 后端可能在 `data` 里放任何东西；取 message 要防着它是个字符串而不是信封。 */
function messageOf(payload: unknown, fallback: string): string {
  if (payload && typeof payload === 'object' && 'message' in payload) {
    const message = (payload as Result<unknown>).message
    if (typeof message === 'string' && message.length > 0) return message
  }
  return fallback
}

function codeOf(payload: unknown): number {
  if (payload && typeof payload === 'object' && 'code' in payload) {
    const code = (payload as Result<unknown>).code
    if (typeof code === 'number') return code
  }
  return -1
}

const http = axios.create({
  baseURL: '/api',
  timeout: 20_000,
  headers: { 'Content-Type': 'application/json' },
})

http.interceptors.request.use((config) => {
  const token = readToken()
  if (token) config.headers.Authorization = `Bearer ${token}`
  return config
})

http.interceptors.response.use(
  // 解包信封：调用方拿到的是 data 本身，不是 {code, message, data}
  (response) => response.data?.data,
  (error: AxiosError) => {
    const status = error.response?.status ?? 0
    const payload = error.response?.data

    if (status === 0) {
      // 后端没起来 / 代理连不上，这是最常见的一种「明明代码没问题」
      ElMessage.error('连不上后端（28080）。确认 `SERVER_PORT=28080 mvn spring-boot:run` 在跑。')
      return Promise.reject(new ApiError(0, -1, '网络不可达'))
    }

    const message = messageOf(payload, error.message)
    const code = codeOf(payload)

    switch (status) {
      case 401:
        // 登录接口的 401 是「用户名或口令错误」，**不是**令牌失效 ——
        // 它压根还没发令牌。两者 HTTP 状态一样，只能靠请求路径分开，
        // 否则用户输错口令时会看到「登录已失效」，而真正的原因（口令不匹配）被这句吞掉。
        if (error.config?.url?.includes('/auth/login')) {
          ElMessage.error(message)
          break
        }
        // 后端没有刷新机制，TOKEN_SECRET 默认空 → 每次重启都换随机密钥，
        // 于是「昨天还好好的，今天一打开就 401」是常态而非异常。提示要说清这一点，
        // 否则用户会以为是自己输错了什么。
        clearToken()
        ElMessage.warning('登录已失效，请重新登录（后端重启会使所有令牌失效）')
        onUnauthorized?.()
        break
      case 403:
        ElMessage.error(`没有权限：${message}`)
        break
      case 404:
        // 后端的 404 是反枚举设计：不存在 **和** 不属于你，都回 404
        ElMessage.error(message || '资源不存在或不属于当前账号')
        break
      case 429:
        // 限流是正常反馈，不是故障：message 里已经带了下一次可试的秒数
        ElMessage.warning(message)
        break
      case 409:
      case 502:
      case 503:
        // 业务拒绝（号源已满 / 重复预约 / 处方未过审 …）原样展示 message
        ElMessage.error(message)
        break
      default:
        ElMessage.error(`请求失败（HTTP ${status}）：${message}`)
    }

    return Promise.reject(new ApiError(status, code, message))
  },
)

/**
 * 响应拦截器已经把 `AxiosResponse` 换成了信封里的 `data`，但 axios 的类型签名不知道这件事。
 * 这四个薄包装把这层不匹配收在一处 —— 调用方 `await listDepartments()` 拿到的就是
 * `DepartmentView[]`，而不是一个还得再 `.data.data` 两层的 AxiosResponse。
 */
export function get<T>(url: string, config?: AxiosRequestConfig): Promise<T> {
  return http.get(url, config) as unknown as Promise<T>
}

export function post<T>(url: string, body?: unknown, config?: AxiosRequestConfig): Promise<T> {
  return http.post(url, body, config) as unknown as Promise<T>
}

export default http
