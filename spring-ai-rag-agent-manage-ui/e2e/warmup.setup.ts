import { expect, test } from '@playwright/test'

import { E2E, openApp } from './support/helpers'

/**
 * T11 预热（warmup）setup：正式用例之前，用真实浏览器把 Vite 的首屏编译跑一遍，
 * 并预热后端「删除」冷路径，让后续用例面对的是热缓存。
 *
 * 为什么需要（实测依据）：
 * - Vite dev server 按需编译：首次访问某路由要现场编译该路由 chunk。慢机器上编译耗时
 *   可能超过用例超时，首条用例的 goto 就卡死（T11 复现：AC1 60s 超时，单跑 AC1 仅 2.1s）。
 * - 后端 KnowledgeBaseService.delete → VectorSyncService.removeKb 在 afterCommit 里
 *   **同步**执行 vectorStore.delete()，首次调用需现场加载 Ollama embedding 模型
 *   （实测 3929ms，之后 168~182ms）。若这次冷启动落在某个用例里，会把该用例拖到超时。
 *
 * 覆盖范围：只预热 AC1–AC6 实际会访问的路由（`/`、`/knowledge`、`/login`），
 * 避免为预热而引入与被测范围无关的失败面（例如 /chat 依赖后端会话接口）。
 *
 * 关键约束：
 * - **必须用真实登录 token**。早期版本注入假 token，/chat 打开时知识库接口 401，
 *   `src/api/http.ts` 会执行 `location.href = '/login'` 硬跳转并打断导航。
 * - 预热失败必须显式失败（`expect` 断言），不能静默跳过。
 */

const WARM_ROUTES = ['/', '/knowledge', '/login']

test('warmup: 预编译前端路由 + 预热删除冷路径', async ({ page }) => {
  test.setTimeout(240_000)

  const pageErrors: string[] = []
  const badResponses: string[] = []
  page.on('pageerror', (err) => pageErrors.push(String(err)))
  page.on('response', (res) => {
    if (!res.url().includes('/api/')) return
    // 404 属预期（预热探针可能访问不存在资源）；401 会硬跳登录页，5xx 说明后端异常
    if (res.status() === 404) return
    if (res.status() === 401 || res.status() >= 500) {
      badResponses.push(`${res.status()} ${res.url()}`)
    }
  })

  const started = Date.now()

  // 1) 首页：确认 dev server 真的在提供页面（webServer 的 url 探测只保证端口通）
  const res = await page.goto('/', { waitUntil: 'commit', timeout: 60_000 })
  expect(res, 'warmup 首页必须返回响应').toBeTruthy()
  expect(res!.status(), 'warmup 首页 HTTP 状态').toBeLessThan(400)
  await expect(page.locator('#app'), 'warmup 首页必须挂载 #app').toBeAttached({ timeout: 120_000 })
  await expect
    .poll(async () => (await page.locator('#app').innerHTML()).length, { timeout: 120_000 })
    .toBeGreaterThan(0)

  // 2) 真实管理员登录 → 注入 localStorage（不能用假 token，见文件头注释）
  const login = await page.request.post('/api/auth/login', { data: E2E.admin })
  expect(login.status(), 'warmup 管理员登录 HTTP 状态').toBe(200)
  const loginBody = await login.json()
  expect(loginBody.code, 'warmup 管理员登录业务码').toBe(0)
  await page.addInitScript(
    ({ token, user }) => {
      localStorage.setItem('token', token)
      localStorage.setItem('user', JSON.stringify(user))
    },
    { token: loginBody.data.token as string, user: loginBody.data.user as Record<string, unknown> },
  )

  // 3) 逐条预热：等 app 挂载且渲染出内容，才算该 chunk 编译成功
  const timings: Record<string, number> = {}
  for (const route of WARM_ROUTES) {
    const t0 = Date.now()
    await openApp(page, route)
    await expect(page.locator('#app'), `warmup ${route} 必须挂载 #app`).toBeAttached({
      timeout: 120_000,
    })
    await expect
      .poll(async () => (await page.locator('#app').innerHTML()).length, { timeout: 120_000 })
      .toBeGreaterThan(0)
    timings[route] = Date.now() - t0
  }

  // 4) 热态基线：知识库列表真实渲染（AC1–AC6 的起点）
  const hotStart = Date.now()
  await openApp(page, '/knowledge')
  await expect(page.locator('.el-table'), 'warmup 热态 /knowledge 必须渲染表格').toBeVisible({
    timeout: 120_000,
  })
  console.log(
    `[e2e] warmup 路由 ${WARM_ROUTES.length} 条, 总计 ${Date.now() - started}ms, ` +
      `逐条: ${JSON.stringify(timings)}, 热态 /knowledge ${Date.now() - hotStart}ms`,
  )

  expect(badResponses, 'warmup 期间 /api 不应出现 401 或 5xx').toEqual([])
  expect(pageErrors, 'warmup 期间不应出现页面异常').toEqual([])

  // 5) 后端删除冷路径预热（Ollama embedding 首次加载约 3.9s，之后约 175ms）
  const hotDeleteStart = Date.now()
  const headers = { Authorization: `Bearer ${loginBody.data.token as string}` }
  const created = await page.request.post('/api/knowledge-bases', {
    headers,
    data: { name: `E2E-WARMUP-${Date.now()}` },
  })
  expect(created.status(), 'warmup 建临时知识库 HTTP 状态').toBe(200)
  const createdBody = await created.json()
  expect(createdBody.code, 'warmup 建临时知识库业务码').toBe(0)

  const deleted = await page.request.post('/api/knowledge-bases/batch-delete', {
    headers,
    data: { ids: [String(createdBody.data.id)] },
  })
  expect(deleted.status(), 'warmup 删除临时知识库 HTTP 状态').toBe(200)
  const deletedBody = await deleted.json()
  expect(deletedBody.code, 'warmup 删除临时知识库业务码').toBe(0)
  expect(deletedBody.data.deleted, 'warmup 删除临时知识库应成功 1 条').toBe(1)
  console.log(`[e2e] warmup 删除冷路径 ${Date.now() - hotDeleteStart}ms（含向量删除）`)
})