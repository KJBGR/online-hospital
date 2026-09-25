import { expect, test, type APIRequestContext } from '@playwright/test'

/**
 * 边界：后端明确会拒的两条路，界面**要把它当成正常反馈显示出来**，而不是白屏或静默。
 *
 * 这两条在面试里是最容易被追问的（「限流了界面怎么办」「驳回的方子能发药吗」），
 * 所以单独立一个文件，且只断言**用户能看到什么**。
 *
 * 顺序有名堂：限流那条会把登录桶打空（按 IP 计的令牌桶），必须放最后 ——
 * 它之前的那条用例还要登录。
 */

/**
 * 发布号源用的日期：**今天 + 8**，本地时区。理由与 01 里同名函数相同，两点都要：
 *
 * 1. 必须在 V3 种子窗口 `[V3 执行日 + 1, V3 执行日 + 7]` **之外**。`POST /api/schedules`
 *    对 `(医生, 日期, 时段)` 是 upsert，写进窗口就是改写种子那 42 行 —— 实测把
 *    `V3SeedIntegrationTest`（断言窗口内 `total_slots = 20`）顶红过。
 * 2. 不能用 `toISOString().slice(0,10)`：那是 UTC 日期，在 UTC+8 的晚上会算成今天。
 */
function bookableDay(): string {
  const d = new Date()
  d.setDate(d.getDate() + 8)
  const mm = String(d.getMonth() + 1).padStart(2, '0')
  const dd = String(d.getDate()).padStart(2, '0')
  return `${d.getFullYear()}-${mm}-${dd}`
}

async function loginData(request: APIRequestContext, username: string, password: string) {
  const response = await request.post('/api/auth/login', { data: { username, password } })
  expect(response.ok(), `登录 ${username} 失败：${response.status()} ${await response.text()}`).toBeTruthy()
  return (await response.json()).data
}

async function loginViaUi(
  page: import('@playwright/test').Page,
  username: string,
  password: string,
): Promise<void> {
  await page.goto('/login')
  await page.locator('input[placeholder="用户名"]').fill(username)
  await page.locator('input[placeholder="口令"]').fill(password)
  await page.getByRole('button', { name: '登录' }).click()
  // 等它离开 /login：click() 返回时 token 还没落进 localStorage，
  // 紧跟其后的 goto 会被路由守卫当成「没登录」踢回登录页（同一处的注释见 01）
  await page.waitForURL((url) => !url.pathname.startsWith('/login'), { timeout: 15_000 })
}

test.describe.configure({ mode: 'serial' })

test('相互作用阻断的处方是「已驳回」，药师页面上不能发药', async ({ page, request }) => {
  // ---- 夹具：走接口造一张必然被阻断的处方（阿司匹林 + 华法林，种子里是 MAJOR 直接边）
  const adminToken = (await loginData(request, 'admin', 'Admin@123')).token
  const doctorLogin = await loginData(request, 'doctor1', 'Doctor@123')

  const publish = await request.post('/api/schedules', {
    headers: { Authorization: `Bearer ${adminToken}` },
    data: {
      doctorId: doctorLogin.profile.userId,
      departmentId: doctorLogin.profile.departmentId,
      workDate: bookableDay(),
      period: 'AM',
      totalSlots: 50,
    },
  })
  expect(publish.ok(), `发布排班失败：${publish.status()} ${await publish.text()}`).toBeTruthy()
  const scheduleId: number = (await publish.json()).data.id

  const username = `e2e-block-${Date.now()}`
  const register = await request.post('/api/auth/register', {
    data: {
      username,
      password: 'Passw0rd!',
      realName: '阻断用例患者',
      phone: `139${String(Date.now() % 100_000_000).padStart(8, '0')}`,
    },
  })
  expect(register.ok()).toBeTruthy()
  const patientToken: string = (await register.json()).data.token
  const patientAuth = { Authorization: `Bearer ${patientToken}` }

  const book = await request.post('/api/appointments', {
    headers: { ...patientAuth, 'Idempotency-Key': crypto.randomUUID() },
    data: { scheduleId },
  })
  expect(book.ok(), `挂号失败：${book.status()} ${await book.text()}`).toBeTruthy()
  const appointmentId: number = (await book.json()).data.id

  expect((await request.post(`/api/appointments/${appointmentId}/pay`, { headers: patientAuth })).ok()).toBeTruthy()

  const consult = await request.post('/api/consultations', {
    headers: patientAuth,
    data: { appointmentId, chiefComplaint: '相互作用阻断用例' },
  })
  expect(consult.ok(), `发起问诊失败：${consult.status()} ${await consult.text()}`).toBeTruthy()
  const consultationId: number = (await consult.json()).data.id

  const doctorAuth = { Authorization: `Bearer ${doctorLogin.token}` }
  expect((await request.post(`/api/consultations/${consultationId}/join`, { headers: doctorAuth })).ok()).toBeTruthy()

  // 药品 id 现查，不写死 —— 药品表和科室表一样，种子 INSERT 不含 id
  const drugIds: number[] = []
  for (const keyword of ['阿司匹林', '华法林']) {
    const found = await request.get(`/api/drugs?keyword=${encodeURIComponent(keyword)}`, { headers: doctorAuth })
    expect(found.ok()).toBeTruthy()
    const items = (await found.json()).data.items
    expect(items.length, `搜不到「${keyword}」`).toBeGreaterThan(0)
    drugIds.push(items[0].id)
  }

  const issue = await request.post('/api/prescriptions', {
    headers: doctorAuth,
    data: {
      consultationId,
      items: drugIds.map((drugId) => ({
        drugId,
        dosage: 1,
        dosageUnit: '片',
        frequency: 'bid',
        timesPerDay: 2,
        durationDays: 3,
        route: '口服',
        quantity: 6,
      })),
    },
  })
  expect(issue.ok(), `开方失败：${issue.status()} ${await issue.text()}`).toBeTruthy()
  const issued = (await issue.json()).data
  expect(issued.review.status, '这对组合在种子里是 MAJOR 直接边，应当被阻断').toBe('REJECTED')
  const prescriptionId: number = issued.prescription.id

  // ---- 药师界面上这条方子的样子
  await loginViaUi(page, 'pharmacist', 'Pharma@123')
  await page.goto(`/pharmacist/prescriptions/${prescriptionId}`)

  await expect(page.locator('.el-tag').filter({ hasText: '已驳回' }).first()).toBeVisible()
  await expect(page.locator('body')).toContainText('这张处方已被驳回，不能发药')
  // 驳回的方子不能发药 —— 按钮根本不该出现，而不是点了报错
  await expect(page.getByRole('button', { name: '发药' })).toHaveCount(0)
  // 阻断的理由要能看到，否则「凭什么驳回」无法反驳。
  //
  // 这里断言的是 `INTERACTION=BLOCK` 这个**枚举摘要**，不是「药物相互作用」这种中文维度名 ——
  // `GET /api/prescriptions/{id}` **不返回四维结构**，只返回后端落库的 `reviewSummary` 串，
  // 四个维度各自的中文名与 detail 只在 `POST /{id}/review` 的响应里才有（而那条不允许在非
  // PENDING_REVIEW 上跑）。所以这一页能给出的理由，最细就到这里。
  await expect(page.locator('body')).toContainText('INTERACTION=BLOCK')
  await expect(page.locator('.el-tag').filter({ hasText: '阻断' }).first()).toBeVisible()
})

test('限流：连续快速登录给出「请 N 秒后重试」，且登录页还在（不是白屏）', async ({ page, request }) => {
  // ---- 先打开登录页并填好，**再**打空桶
  //
  // **为什么不用「连点 25 次登录按钮」**（最初的写法，跑出来是错的）：
  // `el-button :loading` 会把自己置为 disabled，而 Playwright 的 click 会一直等到它可用 ——
  // 于是每次点击都被串行化成「等上一发请求回来」，实测 25 次用了 38 秒。
  // 登录桶是「突发 10 + 之后 1/s」，38 秒补了 38 个令牌，**桶根本抽不干**，断言必然不成立。
  // 而且它会把这条用例的成败绑在按钮的 loading 实现上，那不是被测对象。
  //
  // 打空桶只负责**制造前提**，走着接口并发做；被测的是下一步 —— 界面把后端的 429 如实显示出来。
  await page.goto('/login')
  await page.locator('input[placeholder="用户名"]').fill('no-such-user-e2e')
  await page.locator('input[placeholder="口令"]').fill('Wrong@123')

  const drain = await Promise.all(
    Array.from({ length: 30 }, () =>
      request.post('/api/auth/login', { data: { username: 'no-such-user-e2e', password: 'Wrong@123' } }),
    ),
  )
  const limited = drain.filter((response) => response.status() === 429)
  expect(limited.length, '并发 30 次登录仍未触发限流，桶的容量或口径变了').toBeGreaterThan(0)

  // 顺带锁住一个接口事实：秒数只在 message 里，**没有 Retry-After 头** ——
  // 前端「按提示等几秒」这件事完全依赖它，一旦后端换写法而没人注意，界面就只能说「失败了」
  const firstLimited = limited[0]
  expect(firstLimited.headers()['retry-after']).toBeUndefined()
  expect((await firstLimited.json()).message).toMatch(/请 \d+ 秒后重试/)

  // ⚠️ 光打空一次不够：桶以 1/s 补，而 `click()` 要做可操作性检查（可见 / 稳定 / 可用 /
  // 能收到事件），这几百毫秒里补出的那一个令牌足以让这次登录被**正常处理成 401** ——
  // 断言看到的就不是限流提示。实测就是栽在这里。
  // 所以点击期间持续补刀，把桶**按住**在 0，让这次请求必然吃到 429。
  //
  // 每轮必须是**一批并发**而不是一次 `await`：串行写实测 3 秒才发出去 4 次请求
  // （1.3 次/秒，比 1/s 的补速还慢），桶压根按不住，UI 那次照样 401。
  let draining = true
  const keepBucketEmpty = (async () => {
    while (draining) {
      await Promise.all(
        Array.from({ length: 10 }, () =>
          request.post('/api/auth/login', { data: { username: 'no-such-user-e2e', password: 'Wrong@123' } }),
        ),
      )
    }
  })()

  try {
    await page.getByRole('button', { name: '登录' }).click()

    // 关键断言：后端把「还要等几秒」写在 message 里，而拦截器必须把这句原样显示出来 ——
    // 否则用户只会看到一个不知道该怎么办的失败
    await expect(page.locator('.el-message').filter({ hasText: /请 \d+ 秒后重试/ }).first()).toBeVisible()
  } finally {
    draining = false
    await keepBucketEmpty
  }

  // 限流不是故障：页面结构必须完好，输入框还在（且用户填的内容没被清掉）
  await expect(page.locator('input[placeholder="用户名"]')).toBeVisible()
  await expect(page.locator('input[placeholder="用户名"]')).toHaveValue('no-such-user-e2e')
})
