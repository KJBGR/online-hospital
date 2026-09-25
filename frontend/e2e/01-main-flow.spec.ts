import { expect, test, type APIRequestContext, type Page } from '@playwright/test'

/**
 * 主线端到端：挂号 → 付款 → 问诊 → 接诊 → 对话 → 开方 → 审方 → 发药。
 *
 * <h3>哪些步骤走界面，哪些走接口夹具</h3>
 *
 * **准备数据走接口**（注册新患者、发一个号源、事后取处方 id）—— 这些都是「环境和前置」，
 * 不是被测对象；用界面去造它们只会让用例更长、更脆。
 *
 * **被测的每一步都走界面**：点科室、点挂号、点付款、发起问诊、接诊、发消息、开方、
 * 发药，以及每一步之后的**界面文案断言**。这才是「点了能用」的证据。
 *
 * <h3>为什么患者不能直接用 patient1</h3>
 *
 * V5 有一条「一个患者同时只能有一张有效挂号单」的唯一键约束。种子患者 patient1 在
 * 开发库里早就可能有单子，用它会在挂号那一步撞 1003 而看不出是谁的问题。
 * 所以每次跑都注册一个全新患者 —— 顺便把登录页真走了一遍。
 *
 * <h3>为什么号源发在「今天 + 7 天之外」（见 {@link bookableDay}）</h3>
 *
 * 不是为了好看，是为了**不写坏种子数据**。`POST /api/schedules` 对
 * `(医生, 日期, 时段)` 是 **upsert**（「调整总量」而不是报错），而 V3 种子的号源窗口是
 * `[V3 执行日 + 1, V3 执行日 + 7]` —— 在这段里发布就是**改写种子那 42 行**。
 * 后果实测过一次：`V3SeedIntegrationTest` 断言窗口内每行 `total_slots = 20`，
 * E2E 把 doctor1 明天上下午两行改成 50 之后，`mvn -o test` 多出一个与前端毫无关系的红。
 */

/** 挂号 → 付款 → 发起问诊的那位患者。口令在夹具里现注册时定死。 */
const PATIENT_PASSWORD = 'Passw0rd!'

/**
 * 发布号源用的日期：**今天 + 8**，本地时区。
 *
 * 为什么是 +8 而不是「明天」：V3 的种子窗口是 `[V3 执行日 + 1, V3 执行日 + 7]`，
 * 而 V3 执行日必然 ≤ 今天，所以 +8 永远落在窗口外 —— 于是发布只会新建行，不会改写种子。
 * （`POST /api/schedules` 是 upsert，写进窗口里就把种子那几行的 `total_slots` 改掉了。）
 *
 * 为什么不用 `toISOString().slice(0,10)`：那是 UTC 日期，在 UTC+8 的晚上会算成今天，
 * 于是「发布某天的号源」会整体偏移一天。
 */
function bookableDay(): string {
  const d = new Date()
  d.setDate(d.getDate() + 8)
  const mm = String(d.getMonth() + 1).padStart(2, '0')
  const dd = String(d.getDate()).padStart(2, '0')
  return `${d.getFullYear()}-${mm}-${dd}`
}

/** 登录接口，返回整份 data（token + profile）。夹具用，不走界面。 */
async function loginData(request: APIRequestContext, username: string, password: string) {
  const response = await request.post('/api/auth/login', { data: { username, password } })
  expect(response.ok(), `登录 ${username} 失败：${response.status()} ${await response.text()}`).toBeTruthy()
  return (await response.json()).data
}

/**
 * 走界面的登录。三个角色都用它，顺便覆盖登录页本身。
 *
 * **末尾必须等它离开 `/login`**：`click()` 返回时请求还在飞，token 尚未落进 localStorage。
 * 紧跟其后的 `goto` 会赶在它前面发生，于是路由守卫看到的是「没登录」，把人踢回登录页 ——
 * 表现是「明明登录成功了，下一页却是登录页」，而失败信息完全指不到真正的原因。
 */
async function loginViaUi(page: Page, username: string, password: string): Promise<void> {
  await page.goto('/login')
  await page.locator('input[placeholder="用户名"]').fill(username)
  await page.locator('input[placeholder="口令"]').fill(password)
  await page.getByRole('button', { name: '登录' }).click()
  await page.waitForURL((url) => !url.pathname.startsWith('/login'), { timeout: 15_000 })
}

test.describe.configure({ mode: 'serial' })

test('主线：患者挂号付款问诊 → 医生接诊开方 → 药师发药', async ({ page, browser, request }) => {
  // ---------------------------------------------------------------- 夹具
  const adminToken = (await loginData(request, 'admin', 'Admin@123')).token
  const doctorLogin = await loginData(request, 'doctor1', 'Doctor@123')
  const doctorId: number = doctorLogin.profile.userId
  const departmentId: number = doctorLogin.profile.departmentId

  const department = await request.get('/api/departments', {
    headers: { Authorization: `Bearer ${adminToken}` },
  })
  expect(department.ok()).toBeTruthy()
  const departmentName: string = (await department.json()).data.find(
    (item: { id: number; name: string }) => item.id === departmentId,
  ).name

  // 现发一个号源，日期取 `bookableDay()`（今天 + 8，在 V3 种子窗口之外，见其注释）
  const publish = await request.post('/api/schedules', {
    headers: { Authorization: `Bearer ${adminToken}` },
    data: { doctorId, departmentId, workDate: bookableDay(), period: 'PM', totalSlots: 50 },
  })
  expect(publish.ok(), `发布排班失败：${publish.status()} ${await publish.text()}`).toBeTruthy()

  const username = `e2e-${Date.now()}`
  const register = await request.post('/api/auth/register', {
    data: {
      username,
      password: PATIENT_PASSWORD,
      realName: '端到端测试患者',
      phone: `139${String(Date.now() % 100_000_000).padStart(8, '0')}`,
    },
  })
  expect(register.ok(), `注册患者失败：${register.status()} ${await register.text()}`).toBeTruthy()

  const complaint = `E2E 主诉 ${new Date().toISOString()}`

  // ---------------------------------------------------------------- 患者
  // 登录后落的是「我的挂号」（未付款的单子都在那页处理），挂号本身在另一页 —— 所以从菜单点过去
  await loginViaUi(page, username, PATIENT_PASSWORD)
  await expect(page).toHaveURL(/\/patient\/appointments/)
  await page.getByRole('menuitem', { name: '预约挂号' }).click()
  await expect(page).toHaveURL(/\/patient\/book/)

  // 选科室。默认选中的是最小的那个 id，未必是刚发号源的那个科室。
  //
  // 科室下拉是工具栏里的**第一个** `.el-select`（第二个是「天数」），按位置取。
  // 两种看起来更「语义化」的写法都不成立：
  //   1. `input[placeholder="选择科室"]` —— Element Plus 2.9+ 把占位符渲染成 `<span>`，
  //      那个 `<input>` 只在可搜索时才存在；
  //   2. 按可见文本找「选择科室」—— 页面一挂载就会自动选中第一个科室，占位符随之消失，
  //      所以它从来不是「稳定存在」的锚点，只在数据到位前闪一下。
  const departmentSelect = page.locator('.page-toolbar .el-select').first()
  await departmentSelect.click()
  await page
    .locator('.el-select-dropdown__item:visible')
    .filter({ hasText: departmentName })
    .first()
    .click()

  // 把「天数」从默认的 7 天切到 14 天 —— 号源发在今天 +8，7 天的窗口看不到它。
  // （第二个 `.el-select` 就是它，第一个是科室。）
  await page.locator('.page-toolbar .el-select').nth(1).click()
  await page.locator('.el-select-dropdown__item:visible').filter({ hasText: '14 天' }).first().click()

  const slotRow = page
    .locator('.el-table__row')
    .filter({ hasText: bookableDay() })
    .filter({ hasText: '下午' })
  await expect(slotRow).toHaveCount(1)
  await slotRow.getByRole('button', { name: '挂号' }).click()

  // 挂号成功会跳转到「我的挂号」，单子落在待付款
  await expect(page).toHaveURL(/\/patient\/appointments/)
  const appointmentRow = page.locator('.el-table__row').first()
  await expect(appointmentRow).toContainText('待付款')
  await expect(appointmentRow).toContainText('剩余')

  await appointmentRow.getByRole('button', { name: '付款' }).click()
  await expect(appointmentRow).toContainText('已预约')

  await appointmentRow.getByRole('button', { name: '发起问诊' }).click()
  const consultDialog = page.locator('.el-dialog').filter({ hasText: '发起问诊' })
  await consultDialog.locator('textarea').fill(complaint)
  await consultDialog.getByRole('button', { name: '提交' }).click()

  await expect(page).toHaveURL(/\/consultations\/\d+/)
  const consultationId = Number(page.url().match(/\/consultations\/(\d+)/)![1])
  await expect(page.locator('.el-tag').first()).toContainText('待接诊')
  await page.getByRole('button', { name: '退出' }).click()

  // ---------------------------------------------------------------- 医生
  //
  // ⚠️ 同一个 context 里的两个页面**共享 localStorage**，而 token 就在里头 ——
  // 所以这个 context 只登录一次。第二次 `loginViaUi` 会被路由守卫弹回首页
  // （「已登录还去打开 /login」→ `auth.homePath`），用户名输入框永远不出现，
  // 一路等到超时，而报错指向的是那个无关的输入框。实测踩过，别再写第二次登录。
  const doctorContext = await browser.newContext()

  // 两个页面同时停在队列上：后点的那个拿到 409（队列是 10 秒轮询，它手上的那份已经过期了）。
  // 这是这一层唯一能构造出重复接诊的办法 —— 接诊成功后按钮就消失了，单页面点不出第二次。
  const staleQueuePage = await doctorContext.newPage()
  await loginViaUi(staleQueuePage, 'doctor1', 'Doctor@123')
  await staleQueuePage.goto('/doctor/queue')
  // 按主诉**过滤**，不能取 `.first()`：队列是 `createdAt` 升序，开发库里堆着历次跑
  // 留下的、始终没人接的 WAITING 问诊，第一行往往是上一轮那个（实测就撞上了）。
  await expect(staleQueuePage.locator('.el-table__row').filter({ hasText: complaint })).toHaveCount(1)

  const doctorPage = await doctorContext.newPage()
  // 复用同一份登录态（localStorage 是 context 级的），不重新登录
  await doctorPage.goto('/doctor/queue')
  const queueRow = doctorPage.locator('.el-table__row').filter({ hasText: complaint })
  await expect(queueRow).toHaveCount(1)
  await queueRow.getByRole('button', { name: '接诊' }).click()

  await expect(doctorPage).toHaveURL(/\/consultations\/\d+/)
  await expect(doctorPage.locator('.el-tag').first()).toContainText('问诊中')

  // 队列上那份是陈旧的，再点一次接诊必然撞 409（「当前状态不允许该操作」）
  await staleQueuePage
    .locator('.el-table__row')
    .filter({ hasText: complaint })
    .getByRole('button', { name: '接诊' })
    .click()
  //
  // 断言的是界面**实际**显示的文案：后端 409 的 `message` 给的是状态机那句具体的
  // 「问诊当前为 IN_PROGRESS，不允许因 DOCTOR_JOINED 迁移到 IN_PROGRESS」，
  // 而不是 `ErrorCode.ILLEGAL_STATE_TRANSITION` 的泛化文案「当前状态不允许该操作」。
  // 原计划按泛化文案写的，是错的 —— 拦截器取的是响应里的 `message`，那句话更具体也更有用。
  await expect(staleQueuePage.locator('.el-message').first()).toContainText('不允许因 DOCTOR_JOINED 迁移')

  // 发一条消息
  const reply = `医生回复 ${Date.now()}`
  await doctorPage.locator('textarea[placeholder="输入消息，回车发送"]').fill(reply)
  await doctorPage.getByRole('button', { name: '发送' }).click()
  await expect(doctorPage.locator('.bubble').filter({ hasText: reply })).toHaveCount(1)

  // 开方
  await doctorPage.getByRole('button', { name: '开具处方' }).click()
  await expect(doctorPage).toHaveURL(/\/doctor\/prescribe\/\d+/)

  await doctorPage.getByRole('button', { name: '添加药品' }).click()
  const picker = doctorPage.locator('.el-dialog').filter({ hasText: '选择药品' })
  await picker.locator('input').first().fill('阿司匹林')
  await picker.locator('input').first().press('Enter')
  await expect(picker.locator('.el-table__row').first()).toContainText('阿司匹林')
  await picker.locator('.el-table__row').first().getByRole('button', { name: '选择' }).click()

  // 断言「共 N 项」（处方明细上方的计数），**不去数表格行**：
  // 药品选择器的 el-dialog 关闭后仍留在 DOM 里（Element Plus 默认不 destroy-on-close），
  // 它那张表里也有一行「阿司匹林」，于是全页数行会数出 2 行 ——
  // 看起来像「加了两遍」，其实只是一份隐藏的副本。实测踩过。
  const itemCount = doctorPage.getByText(/^共 \d+ 项$/)
  await expect(itemCount).toHaveText('共 1 项')
  await doctorPage.getByRole('button', { name: '提交并送审' }).click()

  // 审方是同步跑完的：结论就在这个响应里
  await expect(doctorPage.locator('body')).toContainText('审方结论 · 处方号')
  await expect(doctorPage.locator('.el-tag').filter({ hasText: '已通过' })).toHaveCount(1)
  await expect(doctorPage.locator('body')).toContainText('语义审方未启用，这一维没有跑')

  await doctorContext.close()

  // ---------------------------------------------------------------- 药师
  const prescriptionList = await request.get(`/api/prescriptions/consultation/${consultationId}`, {
    headers: { Authorization: `Bearer ${doctorLogin.token}` },
  })
  expect(prescriptionList.ok()).toBeTruthy()
  const prescription = (await prescriptionList.json()).data[0]
  expect(prescription.status).toBe('APPROVED')

  const pharmacistContext = await browser.newContext()
  const pharmacistPage = await pharmacistContext.newPage()
  await loginViaUi(pharmacistPage, 'pharmacist', 'Pharma@123')

  /**
   * 待审队列是**空**的，而这正是设计如此：队列只收 `PENDING_REVIEW`，
   * 而干净处方在开方那一刻就已经是 `APPROVED` 了（语义维默认 SKIPPED，不影响汇总）。
   * 只有某一维跑挂（ERROR）才会留在待审。
   *
   * 所以这条断言是「如实呈现空态」，不是「队列坏了」。
   */
  await pharmacistPage.goto('/pharmacist/pending')
  await expect(pharmacistPage.locator('.el-table__empty-text')).toContainText('没有待审处方')

  // 发药必须由药师签字，而上一步的处方已经是 APPROVED —— 直接进它的详情页。
  // ⚠️ 这里用接口拿到的 id 拼 URL，是因为**后端没有「已通过待发药」的列表**：
  // 药师能看到的列表只有待审队列。这是接口缺口，不是这条用例偷懒，README 里写明了。
  await pharmacistPage.goto(`/pharmacist/prescriptions/${prescription.id}`)
  await expect(pharmacistPage.locator('.el-tag').filter({ hasText: '已通过' }).first()).toBeVisible()
  await expect(pharmacistPage.locator('body')).toContainText('上次审方摘要')

  await pharmacistPage.getByRole('button', { name: '发药' }).click()
  const confirmBox = pharmacistPage.locator('.el-message-box')
  await expect(confirmBox).toContainText('发药是终态')
  await confirmBox.getByRole('button', { name: '确认发药' }).click()

  await expect(pharmacistPage.locator('body')).toContainText('已发药，流程结束')

  await pharmacistContext.close()
})
