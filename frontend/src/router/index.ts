import { createRouter, createWebHistory } from 'vue-router'
import { ElMessage } from 'element-plus'
import { useAuthStore } from '@/stores/auth'
import type { UserRole } from '@/types/api'

/**
 * 路由表。
 *
 * `meta.roles` 是白名单，缺省表示「登录即可」。它的取值来自后端的 `@RequireRole` ——
 * 前端这一层只是不让用户点到注定 403 的页面，**不是安全边界**：真正的判定在服务端，
 * 而服务端的 403/404 才是权威（404 还是刻意做的反枚举：不存在与不属于你，回的是同一个）。
 *
 * 各页面一律懒加载：审方详情那种只有药师会打开的页面没必要进首屏 chunk。
 */
declare module 'vue-router' {
  interface RouteMeta {
    /** 不登录也能访问 */
    public?: boolean
    /** 允许访问的角色；不写表示任何已登录角色都可以 */
    roles?: UserRole[]
    title?: string
  }
}

const router = createRouter({
  history: createWebHistory(),
  routes: [
    {
      path: '/login',
      name: 'login',
      component: () => import('@/views/LoginView.vue'),
      meta: { public: true, title: '登录' },
    },
    {
      // 根路径按角色分流，省得每个角色都要记自己的首页地址
      path: '/',
      redirect: () => {
        const auth = useAuthStore()
        return auth.isLoggedIn ? auth.homePath : '/login'
      },
    },

    // ------------------------------------------------------------ 患者
    {
      // 放在「预约挂号」前面：它是挂号的入口，而它自己**不建任何东西** ——
      // 拿到建议后仍然要回到挂号页选定医生（分诊只是推荐）。
      path: '/patient/triage',
      name: 'patient-triage',
      component: () => import('@/views/patient/TriageView.vue'),
      meta: { roles: ['PATIENT'], title: '分诊建议' },
    },
    {
      path: '/patient/book',
      name: 'patient-book',
      component: () => import('@/views/patient/BookView.vue'),
      meta: { roles: ['PATIENT'], title: '预约挂号' },
    },
    {
      path: '/patient/appointments',
      name: 'patient-appointments',
      component: () => import('@/views/patient/AppointmentsView.vue'),
      meta: { roles: ['PATIENT'], title: '我的挂号' },
    },
    {
      path: '/patient/consultations',
      name: 'patient-consultations',
      component: () => import('@/views/patient/ConsultationsView.vue'),
      meta: { roles: ['PATIENT'], title: '我的问诊' },
    },

    // ------------------------------------------------------------ 医生
    {
      path: '/doctor/queue',
      name: 'doctor-queue',
      component: () => import('@/views/doctor/QueueView.vue'),
      meta: { roles: ['DOCTOR'], title: '待接诊' },
    },
    {
      path: '/doctor/consultations',
      name: 'doctor-consultations',
      component: () => import('@/views/doctor/ConsultationsView.vue'),
      meta: { roles: ['DOCTOR'], title: '我的问诊' },
    },
    {
      path: '/doctor/prescribe/:consultationId',
      name: 'doctor-prescribe',
      component: () => import('@/views/doctor/PrescribeView.vue'),
      meta: { roles: ['DOCTOR'], title: '开具处方' },
    },

    // ------------------------------------------------------------ 药师
    {
      path: '/pharmacist/pending',
      name: 'pharmacist-pending',
      component: () => import('@/views/pharmacist/PendingView.vue'),
      meta: { roles: ['PHARMACIST'], title: '待审处方' },
    },
    {
      path: '/pharmacist/prescriptions/:id',
      name: 'pharmacist-prescription',
      component: () => import('@/views/pharmacist/PrescriptionView.vue'),
      meta: { roles: ['PHARMACIST'], title: '处方审方' },
    },

    // ------------------------------------------------------------ 共用
    {
      // 患者与医生共用同一个会话页：接口一致，能做的动作按「角色 + 状态」区分
      path: '/consultations/:id',
      name: 'consultation',
      component: () => import('@/views/ConsultationView.vue'),
      meta: { roles: ['PATIENT', 'DOCTOR', 'ADMIN'], title: '问诊' },
    },
    {
      path: '/notifications',
      name: 'notifications',
      component: () => import('@/views/NotificationsView.vue'),
      meta: { title: '通知' },
    },
    {
      path: '/admin',
      name: 'admin',
      component: () => import('@/views/AdminView.vue'),
      meta: { roles: ['ADMIN'], title: '概览' },
    },
    {
      // 兜底。放最后，否则会遮住上面每一条
      path: '/:pathMatch(.*)*',
      name: 'not-found',
      component: () => import('@/views/NotFoundView.vue'),
      meta: { public: true, title: '页面不存在' },
    },
  ],
})

router.beforeEach((to) => {
  const auth = useAuthStore()

  if (to.meta.public) {
    // 已登录还去点 /login：直接送回他该在的地方，而不是让他再登一次
    if (to.name === 'login' && auth.isLoggedIn) return auth.homePath
    return true
  }

  if (!auth.isLoggedIn) {
    return { path: '/login', query: { redirect: to.fullPath } }
  }

  const allowed = to.meta.roles
  if (allowed && auth.role && !allowed.includes(auth.role)) {
    ElMessage.error('当前角色没有这个页面的权限')
    return auth.homePath
  }

  return true
})

export default router
