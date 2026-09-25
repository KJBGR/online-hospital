import { createApp } from 'vue'
import { createPinia } from 'pinia'
import ElementPlus from 'element-plus'
import zhCn from 'element-plus/es/locale/lang/zh-cn'
import 'element-plus/dist/index.css'

import App from './App.vue'
import router from './router'
import { setUnauthorizedHandler } from '@/api/client'
import { useAuthStore } from '@/stores/auth'
import './assets/main.css'

const app = createApp(App)

app.use(createPinia())
app.use(router)
// Element Plus 全量引入：这个项目的页面数不多，按需引入那套构建配置换不回多少体积。
// 中文语言包是必要的 —— 否则分页器、日期选择器这些内置控件都是英文的。
app.use(ElementPlus, { locale: zhCn })

/**
 * 401 的收尾动作接在这里，而不是写进 axios 拦截器。
 *
 * 拦截器那边只发信号：它要是直接 import router 和 store，三者就成环
 * （store → api → client → router → store），能不能跑取决于模块求值顺序 ——
 * 那是「有时能跑」的那类 bug。
 */
setUnauthorizedHandler(() => {
  useAuthStore().logout()
  if (router.currentRoute.value.path !== '/login') {
    void router.push({ path: '/login' })
  }
})

app.mount('#app')
