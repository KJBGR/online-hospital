import { expect, test, type APIRequestContext, type Page } from '@playwright/test'

/**
 * 分诊：症状 → 科室 → 挂号。
 *
 * <h3>这条用例要证的只有一件事</h3>
 *
 * **「关键词 → 科室 code → 库里那一行科室 → 界面上显示的名字」这条链真的接通了。**
 * 规则表里写的是 `CARDIO`，库里那一行的名字是「心血管内科」，中间任何一环断了
 * （code 写错、科室被停用、前端没渲染），界面上的表现都是「什么都没匹配到」——
 * 而单元测试看不到这一层。所以这里期望值**不写死名字**，而是从 `/api/departments`
 * 按 code 查回来再比 —— 写死就变成抄一遍种子数据。
 *
 * <h3>为什么第二段是「没匹配到」</h3>
 *
 * 「最近总是失眠」在规则表里一个词都命中不到，而默认配置下模型是关着的，
 * 于是正确答案是**如实说没匹配到**（不是编一个科室、也不是报错）。
 * 这段话容易被当成缺陷顺手「修」掉，所以把它钉在界面上。
 *
 * <h3>为什么不断言医生列表里有几行</h3>
 *
 * 那取决于「今天起 7 天内有没有排班」，而排班是由别的用例发布的 ——
 * 断言行数会把这条用例和它们的执行顺序绑在一起。医生推荐的聚合逻辑由
 * `TriageServiceTest` 覆盖；这里只断言这个区块在、且点了科室能去挂号。
 */
const PATIENT_PASSWORD = 'Passw0rd!'

/** 走界面的登录，与主线用例同一套写法（末尾等它离开 /login，见那边的注释）。 */
async function loginViaUi(page: Page, username: string, password: string): Promise<void> {
  await page.goto('/login')
  await page.locator('input[placeholder="用户名"]').fill(username)
  await page.locator('input[placeholder="口令"]').fill(password)
  await page.getByRole('button', { name: '登录' }).click()
  await page.waitForURL((url) => !url.pathname.startsWith('/login'), { timeout: 15_000 })
}

test.describe.configure({ mode: 'serial' })

test('分诊：症状命中关键词表 → 显示科室 → 带着科室去挂号', async ({ page, request }) => {
  // ---------------------------------------------------------------- 夹具
  // 规则表是拿 code 引用科室的，所以期望的科室名要从后端按 code 查回来
  const departments = await request.get('/api/departments', {
    headers: { Authorization: `Bearer ${await adminToken(request)}` },
  })
  expect(departments.ok()).toBeTruthy()
  const cardio = (await departments.json()).data.find(
    (item: { code: string }) => item.code === 'CARDIO',
  )
  expect(cardio, 'V3 种子里应当有一个 code=CARDIO 的科室').toBeTruthy()

  const username = `e2e-triage-${Date.now()}`
  const register = await request.post('/api/auth/register', {
    data: {
      username,
      password: PATIENT_PASSWORD,
      realName: '分诊测试患者',
      phone: `138${String(Date.now() % 100_000_000).padStart(8, '0')}`,
    },
  })
  expect(register.ok(), `注册患者失败：${register.status()} ${await register.text()}`).toBeTruthy()

  // ---------------------------------------------------------------- 命中关键词
  await loginViaUi(page, username, PATIENT_PASSWORD)
  await page.getByRole('menuitem', { name: '分诊建议' }).click()
  await expect(page).toHaveURL(/\/patient\/triage/)

  await page.locator('textarea').first().fill('胸闷心悸两天了，晚上躺下更明显')
  await page.getByRole('button', { name: '获取建议' }).click()

  // 「依据关键词表匹配」= 走的是规则那条路（默认配置下模型是关着的，
  // 这两个断言一起把「命中规则表」这个结论钉住）
  await expect(page.getByText('依据关键词表匹配')).toBeVisible()
  await expect(page.getByText(cardio.name, { exact: true })).toBeVisible()
  await expect(page.getByText('该科室近 7 天可约的医生')).toBeVisible()

  // 带着科室去挂号：这一跳是分诊与挂号之间唯一的连接点，
  // 断了的表现是「建议给了，但患者到了挂号页还得自己再选一次科室」
  await page.getByRole('button', { name: '去这个科室挂号' }).click()
  await expect(page).toHaveURL(/\/patient\/book\?departmentId=\d+/)
  expect(Number(new URL(page.url()).searchParams.get('departmentId'))).toBe(cardio.id)

  // ---------------------------------------------------------------- 表外症状
  await page.getByRole('menuitem', { name: '分诊建议' }).click()
  await page.locator('textarea').first().fill('最近总是失眠，翻来覆去睡不着')
  await page.getByRole('button', { name: '获取建议' }).click()

  await expect(page.getByText('没有匹配到合适的科室')).toBeVisible()
  await expect(page.getByText('依据关键词表匹配')).toBeHidden()
  // 没有结论时不能出现「去挂号」——那等于编了一个科室出来
  await expect(page.getByRole('button', { name: '去这个科室挂号' })).toBeHidden()
})

/** 科室列表接口要管理员令牌，取一次即可。 */
async function adminToken(request: APIRequestContext): Promise<string> {
  const login = await request.post('/api/auth/login', {
    data: { username: 'admin', password: 'Admin@123' },
  })
  expect(login.ok(), `管理员登录失败：${login.status()}`).toBeTruthy()
  return (await login.json()).data.token
}
