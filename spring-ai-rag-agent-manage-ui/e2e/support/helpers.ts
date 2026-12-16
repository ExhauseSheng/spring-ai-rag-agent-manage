/**
 * T9：AC1–AC6 用例共享工具。
 *
 * 原则：全部走真实链路 —— 真实浏览器（系统 Chrome）→ 5273 前端 dev server
 * → /api 代理 → 隔离后端 8089 → e2e 独立库 spring_ai_rag_agent_manage_e2e。
 * 绝不复用 8088 / 5173 用户实例，也不 mock 任何接口。
 *
 * 登录：优先用真实 API（经 5273 代理打到 8089）拿到 token，再注入
 * localStorage.token / localStorage.user，避免每个用例重复过验证码；
 * AC5 另有真实 UI 登录的旁证（captcha 在 e2e profile 关闭）。
 *
 * DB 直连只用于两件事：AC6 的 audit_log 断言、按名字取知识库 id。
 */
import { expect, type Page } from '@playwright/test'
import mysql from 'mysql2/promise'
import type { Connection, RowDataPacket } from 'mysql2/promise'

import { seed } from './seed.mjs'

/** 前端每页条数（KnowledgeListView.vue 的 PAGE_SIZE）。 */
export const KB_PAGE_SIZE = 20

export const E2E = {
  uiPort: Number(process.env.E2E_UI_PORT || 5273),
  backendPort: Number(process.env.E2E_BACKEND_PORT || 8089),
  db: {
    host: process.env.E2E_DB_HOST || '127.0.0.1',
    port: Number(process.env.E2E_DB_PORT || 3306),
    user: process.env.E2E_DB_USER || 'root',
    password: process.env.E2E_DB_PASSWORD || 'root',
    database: process.env.E2E_DB_NAME || 'spring_ai_rag_agent_manage_e2e',
  },
  admin: { username: 'admin', password: 'admin123' },
  user: { username: 'e2e_user', password: 'pass1234' },
}

/** 每个 spec 起手重建种子，保证用例之间不互相污染（种子本身幂等）。 */
export async function resetData() {
  return seed()
}

/** 真实调用登录接口（经 5273 前端代理 → 8089），返回 { token, user }。 */
export async function apiLogin(page: Page, username: string, password: string) {
  const res = await page.request.post('/api/auth/login', {
    data: { username, password },
  })
  expect(res.status(), `登录接口 HTTP 状态（${username}）`).toBe(200)
  const body = await res.json()
  expect(body.code, `登录接口业务码（${username}）`).toBe(0)
  return body.data as { token: string; user: Record<string, unknown> }
}

/** 以指定账号登录：真实 API 取 token → 注入 localStorage，后续导航即已登录。 */
export async function loginAs(page: Page, username: string, password: string) {
  const data = await apiLogin(page, username, password)
  await page.addInitScript(
    ({ token, user }) => {
      localStorage.setItem('token', token)
      localStorage.setItem('user', JSON.stringify(user))
    },
    { token: data.token, user: data.user },
  )
  return data
}

/**
 * 打开应用：只等「文档已提交」（waitUntil: 'commit'），随后的就绪判断交给 locator 断言。
 *
 * 为什么不用 `load` 也不够用 `domcontentloaded`（T11 实测结论）：
 * - `DOMContentLoaded` 必须等**延迟执行的 module script 全部执行完**；`load` 还要等
 *   样式表 / 图片等资源。Vite dev server 是「按需编译」，首次访问某路由时该路由的
 *   chunk 要现场编译，慢机器上可能超过滚动超时——两个事件都还没触发，`goto` 就超时了。
 * - 确定性复现：把一个 module 请求人为延迟 70s，
 *   `goto(load)` 与 `goto(domcontentloaded)` 都只能等到超时（15s/15s），
 *   而 `goto(commit)` 17ms 就返回。这正是组长机器上 AC1 卡满 60s 的机制。
 * - 改成 commit 后，`goto` 不再被编译/执行耗时绑架，真实就绪由调用方的
 *   `expect(locator)` 断言（如 `.el-table` 可见、行数正确）来保证——断言强度不降反升。
 *
 * 仍保留对「导航被替换」的限次重试（ERR_ABORTED 等），其余错误原样抛出，不掩盖缺陷。
 */
export async function openApp(page: Page, pathname: string) {
  const deadline = Date.now() + 60_000
  for (let attempt = 1; ; attempt++) {
    try {
      await page.goto(pathname, { waitUntil: 'commit', timeout: 30_000 })
      break
    } catch (e) {
      const message = (e as Error).message
      const retryable = /ERR_ABORTED|frame was detached|Execution context was destroyed|interrupted by another navigation/i.test(
        message,
      )
      if (attempt >= 3 || !retryable || Date.now() > deadline) {
        throw e
      }
      await page.waitForTimeout(250 * attempt)
    }
  }
}

/** 打开知识库列表，并等待真实数据渲染完成（无路由跳转 + 无 loading 遮罩 + 行数确定）。 */
export async function openKnowledge(page: Page, expectedRows?: number) {
  await openApp(page, '/knowledge')
  // 路由守卫在 token 无效/缺失时会跳 /login：这里显式失败，避免后续断言报出难以理解的错
  await expect(page, '未停留在知识库列表页（可能被路由守卫或 401 处理跳转到登录页）').toHaveURL(
    /\/knowledge$/,
    { timeout: 60_000 },
  )
  await expect(page.locator('.el-loading-mask')).toHaveCount(0, { timeout: 60_000 })
  await expect(page.locator('.el-table')).toBeVisible({ timeout: 60_000 })
  if (expectedRows != null) {
    await waitRows(page, expectedRows, 30_000)
  } else {
    await expect(rows(page).first()).toBeVisible({ timeout: 30_000 })
  }
}

export const rows = (page: Page) => page.locator('.el-table__body tr.el-table__row')
export const batchButton = (page: Page) => page.getByRole('button', { name: /^批量删除/ })
export const rowCheckbox = (page: Page, index: number) =>
  rows(page).nth(index).locator('.el-checkbox')
export const headerSelectAll = (page: Page) => page.locator('.el-table__header .el-checkbox')
export const messageBox = (page: Page) => page.locator('.el-message-box')
export const pager = (page: Page) => page.locator('.pager')

/** 轮询等待表格行数稳定到期望值（服务端分页，行数变化是异步的）。 */
export async function waitRows(page: Page, expected: number, timeout = 20_000) {
  await expect.poll(() => rows(page).count(), { timeout }).toBe(expected)
}

/** 等待一次列表加载彻底结束：无 loading 遮罩且行数符合期望。 */
export async function waitLoaded(page: Page, expected: number, timeout = 20_000) {
  await waitRows(page, expected, timeout)
  await expect(page.locator('.el-loading-mask')).toHaveCount(0)
}

/** 单元格文本（第 1 列是名称；管理员多一列 selection）。 */
export async function rowName(page: Page, index: number, admin = true): Promise<string> {
  const col = admin ? 1 : 0
  return (await rows(page).nth(index).locator('td').nth(col).innerText()).trim()
}

export async function currentRowNames(page: Page, admin = true): Promise<string[]> {
  const count = await rows(page).count()
  const names: string[] = []
  for (let i = 0; i < count; i++) {
    names.push(await rowName(page, i, admin))
  }
  return names
}

export async function gotoNextPage(page: Page) {
  await page.locator('.el-pagination .btn-next').click()
}

/** 勾选指定行 → 点批量删除 → 在确认框点「确定」，并等确认框消失。 */
export async function confirmBatchDelete(page: Page, indices: number[]) {
  for (const i of indices) {
    await rowCheckbox(page, i).click()
  }
  await batchButton(page).click()
  const dialog = messageBox(page)
  await expect(dialog).toBeVisible()
  await dialog.getByRole('button', { name: '确定' }).click()
  await expect(dialog).toBeHidden()
}

/** 收集 /api/knowledge-bases/page 的请求 URL（含 page / size 查询参数）。 */
export function collectPageRequests(page: Page) {
  const urls: string[] = []
  page.on('request', (req) => {
    if (req.url().includes('/api/knowledge-bases/page')) {
      urls.push(req.url())
    }
  })
  return urls
}

/** 收集 POST /batch-delete 请求体（用于「取消不得发起删除」断言）。 */
export function collectBatchDeleteCalls(page: Page) {
  const bodies: unknown[] = []
  page.on('request', (req) => {
    if (
      req.method() === 'POST' &&
      req.url().includes('/api/knowledge-bases/batch-delete')
    ) {
      try {
        bodies.push(req.postDataJSON())
      } catch {
        bodies.push(req.postData())
      }
    }
  })
  return bodies
}

/** 从 /page 响应体里取分页字段类型（AC4 要求 total/current 是 JSON number）。 */
export function collectPageResponses(page: Page) {
  const seen: { url: string; total: unknown; current: unknown; size: unknown; records: number }[] = []
  page.on('response', async (res) => {
    if (!res.url().includes('/api/knowledge-bases/page')) return
    try {
      const body = await res.json()
      const data = body?.data
      if (!data) return
      seen.push({
        url: res.url(),
        total: data.total,
        current: data.current,
        size: data.size,
        records: Array.isArray(data.records) ? data.records.length : -1,
      })
    } catch {
      // 忽略非 JSON 响应
    }
  })
  return seen
}

// ===== DB 直连（只读断言 + 按名取 id） =====

export async function withDb<T>(fn: (conn: Connection) => Promise<T>): Promise<T> {
  const conn = await mysql.createConnection({
    ...E2E.db,
    supportBigNumbers: true,
    bigNumberStrings: true,
  })
  try {
    return await fn(conn)
  } finally {
    await conn.end()
  }
}

export async function kbIdByName(name: string): Promise<string> {
  return withDb(async (conn) => {
    const [found] = await conn.query<RowDataPacket[]>(
      'SELECT id FROM knowledge_base WHERE name = ?',
      [name],
    )
    expect(found.length, `知识库 ${name} 应存在且唯一`).toBe(1)
    return String(found[0].id)
  })
}

export async function kbExists(id: string): Promise<boolean> {
  return withDb(async (conn) => {
    const [found] = await conn.query<RowDataPacket[]>(
      'SELECT id FROM knowledge_base WHERE id = ?',
      [id],
    )
    return found.length > 0
  })
}

export interface AuditRow {
  id: string
  event_type: string
  actor_id: string | null
  actor_username: string | null
  actor_role: string | null
  target_type: string
  target_ids: string | null
  result: string
  deleted_count: number
  failed_count: number
  fail_detail: string | null
  ip: string | null
  cost_ms: number | null
}

function toAuditRow(row: RowDataPacket): AuditRow {
  return {
    id: String(row.id),
    event_type: String(row.event_type),
    actor_id: row.actor_id == null ? null : String(row.actor_id),
    actor_username: row.actor_username == null ? null : String(row.actor_username),
    actor_role: row.actor_role == null ? null : String(row.actor_role),
    target_type: String(row.target_type),
    target_ids: row.target_ids == null ? null : String(row.target_ids),
    result: String(row.result),
    deleted_count: Number(row.deleted_count),
    failed_count: Number(row.failed_count),
    fail_detail: row.fail_detail == null ? null : String(row.fail_detail),
    ip: row.ip == null ? null : String(row.ip),
    cost_ms: row.cost_ms == null ? null : Number(row.cost_ms),
  }
}

export async function auditCount(): Promise<number> {
  return withDb(async (conn) => {
    const [r] = await conn.query<RowDataPacket[]>('SELECT COUNT(*) AS n FROM audit_log')
    return Number(r[0].n)
  })
}

/** 取最新的审计行（created_at 秒级精度 → 用雪花 id 兜底定序）。 */
export async function latestAuditRow(): Promise<AuditRow> {
  return withDb(async (conn) => {
    const [r] = await conn.query<RowDataPacket[]>(
      'SELECT * FROM audit_log ORDER BY created_at DESC, id DESC LIMIT 1',
    )
    expect(r.length, 'audit_log 应至少有一行').toBeGreaterThan(0)
    return toAuditRow(r[0])
  })
}

export async function auditRowsForBatchDelete(): Promise<AuditRow[]> {
  return withDb(async (conn) => {
    const [r] = await conn.query<RowDataPacket[]>(
      "SELECT * FROM audit_log WHERE event_type = 'KB_BATCH_DELETE' ORDER BY created_at DESC, id DESC",
    )
    return r.map(toAuditRow)
  })
}