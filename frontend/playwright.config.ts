import { defineConfig, devices } from '@playwright/test'

/**
 * 端到端配置。
 *
 * <h3>为什么后端不在 webServer 里一块儿起</h3>
 *
 * `mvn spring-boot:run` 会 fork 一个 JVM，Playwright 到点杀的是 maven 那个进程，
 * forked JVM 不跟着走 —— 于是端口一直被占着，下一次跑要么复用了一个「其实已经跑起来
 * 但代码是旧的」后端，要么直接 bind 失败。这类问题排查起来比它省下的那条命令贵得多。
 * 所以：**后端由人显式起**（README 的启动命令），这里只管 Vite。
 *
 * <h3>baseURL 为什么是 5173 而不是 28080</h3>
 *
 * 浏览器里跑的是 dev server，`/api` 由 Vite 代理转发到后端（后端一处 CORS 都没配）。
 * 请求夹具也用同一个 baseURL，走同一条代理 —— 这样夹具与浏览器看到的是同一个后端，
 * 不会出现「夹具打的是 A 环境、页面打的是 B 环境」。
 */
const BASE_URL = process.env.E2E_BASE_URL ?? 'http://localhost:5173'

export default defineConfig({
  testDir: './e2e',
  // 整条链是有顺序的（挂号 → 接诊 → 开方 → 发药），必须串行
  fullyParallel: false,
  workers: 1,
  retries: 0,
  // 主线那条用例要把挂号 → 付款 → 问诊 → 接诊 → 对话 → 开方 → 审方 → 发药 全点一遍，
  // 中途还有两处 10 秒轮询（医生队列、药师队列）等它自己刷新，90 秒是不够的 ——
  // 不够的表现是「超时在某个无关的 locator 上」，看不出真正的原因。
  timeout: 180_000,
  expect: { timeout: 15_000 },

  reporter: [['list']],

  use: {
    baseURL: BASE_URL,
    locale: 'zh-CN',
    timezoneId: 'Asia/Shanghai',
    trace: 'retain-on-failure',
    video: 'off',
  },

  projects: [{ name: 'chromium', use: { ...devices['Desktop Chrome'] } }],

  webServer: {
    command: 'npm run dev',
    url: BASE_URL,
    // 本机往往已经开着 dev server；复用比抢占端口好
    reuseExistingServer: true,
    timeout: 60_000,
  },
})
