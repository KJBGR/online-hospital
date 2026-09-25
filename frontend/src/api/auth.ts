import { get, post } from './client'
import type { LoginRequest, LoginResult, Profile, RegisterRequest } from '@/types/api'

/**
 * 登录。响应里带 token、expiresInSeconds（43200 = 12 小时）和 profile。
 *
 * 这个入口按 **IP** 限流（突发 10 次 + 之后 1/s），所以同一台机器上连着试几个账号
 * 会撞 429 —— 那是限流，不是账号有问题。
 */
export function login(body: LoginRequest) {
  return post<LoginResult>('/auth/login', body)
}

/** 注册。**请求体里没有 role**，服务端写死 PATIENT。 */
export function register(body: RegisterRequest) {
  return post<LoginResult>('/auth/register', body)
}

/** 当前身份。和登录响应里的 profile 是同一份，但不会顺带签发新 token。 */
export function me() {
  return get<Profile>('/auth/me')
}
