import { computed, ref } from 'vue'
import { defineStore } from 'pinia'
import { login as loginApi, me as meApi } from '@/api/auth'
import { clearToken, readToken, writeToken } from '@/api/client'
import type { Profile, UserRole } from '@/types/api'

const PROFILE_KEY = 'oh.profile'

/**
 * profile 也进 localStorage：它只是个显示用的副本。
 * 后端重启后 token 会失效，那时 401 拦截器会把两者一起清掉 —— 所以这里不存在
 * 「本地有 profile 但其实没登录」的窗口期。
 */
function readProfile(): Profile | null {
  const raw = localStorage.getItem(PROFILE_KEY)
  if (!raw) return null
  try {
    return JSON.parse(raw) as Profile
  } catch {
    // 存坏了就当没存。让它抛出去会把整个应用卡在白屏上，而这份数据是可再生的
    localStorage.removeItem(PROFILE_KEY)
    return null
  }
}

export interface MenuItem {
  path: string
  label: string
}

export const useAuthStore = defineStore('auth', () => {
  const token = ref<string | null>(readToken())
  const profile = ref<Profile | null>(readProfile())

  const isLoggedIn = computed(() => token.value !== null)
  const role = computed<UserRole | null>(() => profile.value?.role ?? null)
  const displayName = computed(() => profile.value?.realName ?? profile.value?.username ?? '')

  /** 登录后该去哪里。路由守卫和「已登录还去打开 /login」都靠它。 */
  const homePath = computed(() => {
    switch (role.value) {
      case 'PATIENT':
        return '/patient/appointments'
      case 'DOCTOR':
        return '/doctor/queue'
      case 'PHARMACIST':
        return '/pharmacist/pending'
      case 'ADMIN':
        return '/admin'
      default:
        return '/login'
    }
  })

  /**
   * 侧边菜单按角色生成。
   *
   * 这里只列主线上的页面。运维类的（死信、号源管理、路由表）没有做 ——
   * 后端有接口，但它们不是这个项目要演示的东西。
   */
  const menus = computed<MenuItem[]>(() => {
    switch (role.value) {
      case 'PATIENT':
        return [
          { path: '/patient/triage', label: '分诊建议' },
          { path: '/patient/book', label: '预约挂号' },
          { path: '/patient/appointments', label: '我的挂号' },
          { path: '/patient/consultations', label: '我的问诊' },
        ]
      case 'DOCTOR':
        return [
          { path: '/doctor/queue', label: '待接诊' },
          { path: '/doctor/consultations', label: '我的问诊' },
        ]
      case 'PHARMACIST':
        return [{ path: '/pharmacist/pending', label: '待审处方' }]
      case 'ADMIN':
        return [{ path: '/admin', label: '概览' }]
      default:
        return []
    }
  })

  function keep(nextToken: string, nextProfile: Profile): void {
    token.value = nextToken
    profile.value = nextProfile
    writeToken(nextToken)
    localStorage.setItem(PROFILE_KEY, JSON.stringify(nextProfile))
  }

  async function login(username: string, password: string): Promise<Profile> {
    const result = await loginApi({ username, password })
    keep(result.token, result.profile)
    return result.profile
  }

  async function refresh(): Promise<void> {
    // 只在已经有 token 时调，避免未登录状态下白撞一次 401
    if (!token.value) return
    const fresh = await meApi()
    profile.value = fresh
    localStorage.setItem(PROFILE_KEY, JSON.stringify(fresh))
  }

  function logout(): void {
    token.value = null
    profile.value = null
    clearToken()
    localStorage.removeItem(PROFILE_KEY)
  }

  return {
    token,
    profile,
    isLoggedIn,
    role,
    displayName,
    homePath,
    menus,
    login,
    refresh,
    logout,
  }
})
