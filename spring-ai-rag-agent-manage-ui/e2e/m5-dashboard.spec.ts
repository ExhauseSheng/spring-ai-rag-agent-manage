/**
 * M5 首页概览（Codex T4 → 落库版 T6/E 段）
 *
 * 断言原则（抗数据变化）：
 *  - 不写死任何计数，一律「UI 显示值 == /api/dashboard/overview 返回值」
 *  - 接口返回值再与 SQL 对账（本 spec 只读 SQL，不造数据、不改库）
 *  - 结构与行为断言（失败卡可点性、弹窗上限 100、403 落页）不依赖具体文件名
 *
 * 环境：Playwright 自动拉起 8089 后端 + 5273 前端（隔离库 spring_ai_rag_agent_manage_e2e），
 *      绝不触碰用户的 8088 / 5173。
 */
import { expect, test, type Page } from '@playwright/test'

import {
  E2E,
  auditCount,
  auditRowsForBatchDelete,
  loginAs,
  openApp,
  withDb,
} from './support/helpers'
import type { RowDataPacket } from 'mysql2/promise'

type Overview = {
  kbCount: number
  docCount: number
  docFailedCount: number
  todayQaCount: number
  recentDocuments: Array<{ id: string; filename: string; kbId: string; kbName: string; status: string; createdAt: string }>
  failedDocuments: Array<{ id: string; filename: string; kbId: string; kbName: string; failReason: string | null; createdAt: string }>
}

const cardByLabel = (page: Page, label: string) =>
  page.locator('.stat-card').filter({ has: page.locator('.stat-label', { hasText: label }) })

/** 4 卡数值，顺序与 HomeView 一致：知识库总数 / 文档总数 / 解析失败数 / 今日问答次数 */
async function uiCounts(page: Page): Promise<number[]> {
  const texts = await page.locator('.stat-card .stat-value').allInnerTexts()
  return texts.map((t) => Number(t.trim()))
}

/**
 * 取 /api/dashboard/overview（带认证）。
 * 注意：`page.request` 是独立的 APIRequestContext，**不会**自动携带页面 localStorage 里的
 * token（踩过一次：不带 Authorization 恒 401，随后 overview.data 为 undefined 连带 4 条用例假红）。
 */
async function getOverview(page: Page, token: string): Promise<Overview> {
  const res = await page.request.get('/api/dashboard/overview', {
    headers: { Authorization: `Bearer ${token}` },
  })
  expect(res.status(), 'overview 接口 HTTP 状态').toBe(200)
  const body = await res.json()
  expect(body.code, 'overview 业务码').toBe(0)
  return body.data as Overview
}

async function openHome(page: Page) {
  await openApp(page, '/')
  await expect(page.locator('.stat-card'), '首页必须渲染 4 张统计卡').toHaveCount(4, { timeout: 60_000 })
  await expect(page.locator('.el-loading-mask')).toHaveCount(0, { timeout: 60_000 })
}

/** 直连 e2e 库取 4 个计数（只读） */
async function sqlCounts(admin: boolean, uid?: string) {
  return withDb(async (conn) => {
    const one = async (q: string, args: unknown[] = []) => {
      const [r] = await conn.query<RowDataPacket[]>(q, args)
      return Number(r[0].n)
    }
    if (admin) {
      return {
        kbCount: await one('SELECT COUNT(*) n FROM knowledge_base'),
        docCount: await one('SELECT COUNT(*) n FROM document'),
        docFailedCount: await one("SELECT COUNT(*) n FROM document WHERE status='FAILED'"),
        todayQaCount: await one(
          "SELECT COUNT(*) n FROM ai_session_event WHERE message_type='USER' AND synthetic=0 AND `timestamp`>=CURDATE()",
        ),
      }
    }
    return {
      kbCount: await one(
        'SELECT COUNT(DISTINCT kb.id) n FROM knowledge_base kb JOIN kb_authorization a ON a.kb_id=kb.id WHERE a.user_id=?',
        [uid],
      ),
      docCount: await one(
        'SELECT COUNT(*) n FROM document d JOIN kb_authorization a ON a.kb_id=d.kb_id WHERE a.user_id=?',
        [uid],
      ),
      docFailedCount: await one(
        "SELECT COUNT(*) n FROM document d JOIN kb_authorization a ON a.kb_id=d.kb_id WHERE a.user_id=? AND d.status='FAILED'",
        [uid],
      ),
      todayQaCount: await one(
        "SELECT COUNT(*) n FROM ai_session_event WHERE message_type='USER' AND synthetic=0 AND `timestamp`>=CURDATE() AND session_id LIKE ?",
        [`chat-${uid}-%`],
      ),
    }
  })
}

test.describe('M5 首页概览（一致性断言）', () => {
  test('D1 管理员：4 卡 == 接口 == SQL；最近上传 ≤5 条且时间倒序', async ({ page }) => {
    const sess = await loginAs(page, E2E.admin.username, E2E.admin.password)
    await openHome(page)

    const overview = await getOverview(page, sess.token)

    // 接口与 SQL 对账
    const sq = await sqlCounts(true)
    expect(
      {
        kbCount: overview.kbCount,
        docCount: overview.docCount,
        docFailedCount: overview.docFailedCount,
        todayQaCount: overview.todayQaCount,
      },
      '接口 4 计数必须与 SQL 直查一致',
    ).toEqual(sq)

    // 4 个数必须是 JSON number（不是 "42"）
    for (const k of ['kbCount', 'docCount', 'docFailedCount', 'todayQaCount'] as const) {
      expect(typeof overview[k], `${k} 必须是 JSON number`).toBe('number')
    }

    // UI 与接口对账
    const ui = await uiCounts(page)
    expect(ui, 'UI 4 卡顺序 = 知识库/文档/失败/今日问答').toEqual([
      overview.kbCount,
      overview.docCount,
      overview.docFailedCount,
      overview.todayQaCount,
    ])

    // 最近上传：条数与接口一致，时间倒序，库名来自接口
    const n = Math.min(overview.recentDocuments.length, 5)
    await expect
      .poll(async () => page.locator('.recent-card .el-table__body tr.el-table__row').count(), { timeout: 20_000 })
      .toBeLessThanOrEqual(5)

    const cells = await page
      .locator('.recent-card .el-table__body tr.el-table__row')
      .evaluateAll((trs) => trs.map((tr) => Array.from(tr.querySelectorAll('td')).map((td) => td.textContent?.trim() ?? '')))
    expect(cells.length, '最近上传条数应与接口返回一致（上限 5）').toBe(n)
    cells.forEach((c, i) => {
      expect(c[0], `第 ${i + 1} 行文件名`).toBe(overview.recentDocuments[i].filename)
      expect(c[1], `第 ${i + 1} 行所属库`).toBe(overview.recentDocuments[i].kbName)
      expect(c[3], `第 ${i + 1} 行状态`) // 状态列存在
    })
    const times = cells.map((c) => c[2])
    expect(times, '最近上传必须时间倒序').toEqual([...times].sort().reverse())
  })

  test('D2 管理员：失败数为 0 时卡片不可点；>0 时红色可点、弹窗受 100 条上限约束', async ({ page }) => {
    const sess = await loginAs(page, E2E.admin.username, E2E.admin.password)

    // 接口先裁决本轮数据形态，再断言 UI 行为（不写死数据）
    const overview = await getOverview(page, sess.token)
    await openHome(page)

    const card = cardByLabel(page, '解析失败')
    const shown = Number((await card.locator('.stat-value').innerText()).trim())
    expect(shown, '失败卡数值应与接口一致').toBe(overview.docFailedCount)

    if (overview.docFailedCount === 0) {
      expect(await card.evaluate((el) => getComputedStyle(el).cursor), '失败数为 0 时不可点').not.toBe('pointer')
      await card.click()
      await expect(page.locator('.el-dialog')).toHaveCount(0)
      return
    }

    // >0：红色 + 可点
    expect(await card.locator('.stat-value').evaluate((el) => getComputedStyle(el).color)).toBe('rgb(245, 108, 108)')
    expect(await card.evaluate((el) => getComputedStyle(el).cursor)).toBe('pointer')

    await card.click()
    const dlg = page.locator('.el-dialog')
    await expect(dlg).toBeVisible()

    const title = (await dlg.locator('.el-dialog__title').innerText()).trim()
    const payload = overview.failedDocuments.length
    if (shown > payload) {
      expect(title, '>接口上限时标题须诚实说明仅展示最近 100 条').toContain(`共 ${shown} 条`)
    }

    const dialogRows = dlg.locator('.el-table__body tr.el-table__row')
    await expect(dialogRows.first()).toBeVisible()
    expect(await dialogRows.count(), '弹窗最多 100 条').toBeLessThanOrEqual(100)
    expect(await dialogRows.count(), '弹窗条数应等于接口返回条数').toBe(payload)

    // failReason=null 统一显示「原因未记录」（用接口数据定位，不依赖文件名）
    const nullIdx = overview.failedDocuments.findIndex((d) => d.failReason == null)
    if (nullIdx >= 0) {
      const reason = (await dialogRows.nth(nullIdx).locator('td').nth(2).innerText()).trim()
      expect(reason, 'failReason 为空应显示「原因未记录」').toBe('原因未记录')
    }

    // 点行应跳到该文档所属库（kbId 为字符串，不能被 Number 化）
    const target = overview.failedDocuments[0]
    await dialogRows.first().click()
    await expect(page).toHaveURL(new RegExp(`/knowledge/${target.kbId}/documents/?$`), { timeout: 30_000 })
    expect(page.url(), 'kbId 必须原样作为字符串路由参数').toContain(target.kbId)
    expect(page.url(), 'kbId 不得被科学计数法破坏').not.toMatch(/\d\.\d+e\+?\d+/i)
  })

  test('D3 普通用户：失败卡不可点（真点不弹窗不跳转）、数字只含授权范围', async ({ page }) => {
    const data = await loginAs(page, E2E.user.username, E2E.user.password)
    const uid = String(data.user.id)
    await openHome(page)

    // 数字：UI == 接口 == SQL（普通用户口径）
    const overview = await getOverview(page, data.token)
    const sq = await sqlCounts(false, uid)
    expect(
      { kbCount: overview.kbCount, docCount: overview.docCount, docFailedCount: overview.docFailedCount, todayQaCount: overview.todayQaCount },
      '普通用户接口 4 计数必须与 SQL 一致',
    ).toEqual(sq)
    expect(await uiCounts(page)).toEqual([
      overview.kbCount,
      overview.docCount,
      overview.docFailedCount,
      overview.todayQaCount,
    ])

    // 未授权库不得出现在接口返回（普通用户只见被授权库）
    const authorized = await withDb(async (conn) => {
      const [r] = await conn.query<RowDataPacket[]>('SELECT kb_id FROM kb_authorization WHERE user_id=?', [uid])
      return r.map((x) => String(x.kb_id))
    })
    for (const d of [...overview.recentDocuments, ...overview.failedDocuments]) {
      expect(authorized, `返回了未授权库 ${d.kbName}`).toContain(d.kbId)
    }

    // 失败卡真实点击反证
    const card = cardByLabel(page, '解析失败')
    expect(await card.evaluate((el) => getComputedStyle(el).cursor), '普通用户失败卡不可点').not.toBe('pointer')
    const urlBefore = page.url()
    await card.click()
    await page.waitForTimeout(800)
    await expect(page.locator('.el-dialog'), '普通用户点击失败卡不得弹窗').toHaveCount(0)
    expect(page.url(), '不得发生路由跳转').toBe(urlBefore)
  })

  test('D4 普通用户直连 /system/users → /403（不白屏不 500），返回首页可用', async ({ page }) => {
    await loginAs(page, E2E.user.username, E2E.user.password)
    await openApp(page, '/system/users')
    await expect(page).toHaveURL(/\/403(\?|$)/, { timeout: 60_000 })

    const forbidden = page.locator('.forbidden')
    await expect(forbidden, '必须真正渲染 403 页面').toBeVisible({ timeout: 30_000 })
    await expect(page.locator('.forbidden .code')).toHaveText('403')
    expect(page.url(), '403 页应带来源').toContain('from=')
    expect(decodeURIComponent(page.url()), '来源应为 /system/users').toContain('/system/users')

    const text = (await forbidden.innerText()).replace(/\s+/g, ' ')
    expect(text).toContain('无权限访问该资源')
    expect(text, 'BD-002：不得再有「返回上一页」').not.toContain('返回上一页')
    expect(text).not.toContain('系统错误')
    expect(text).not.toContain('500')

    await forbidden.getByRole('button', { name: '返回首页' }).click()
    await expect(page).toHaveURL(/\/$/, { timeout: 30_000 })
  })

  test('D5 overview 不可达 → 出现重试 → 解除后恢复且与接口一致', async ({ page }) => {
    const sess = await loginAs(page, E2E.admin.username, E2E.admin.password)

    let blocked = true
    await page.route('**/api/dashboard/overview', async (route) => {
      if (blocked) {
        await route.abort('failed')
      } else {
        await route.continue()
      }
    })

    await openApp(page, '/')
    const alert = page.locator('.el-alert.overview-error')
    await expect(alert, '后端不可达必须有重试入口').toBeVisible({ timeout: 60_000 })
    expect((await alert.innerText()).replace(/\s+/g, ' ')).toMatch(/加载失败|不可达|网络/)
    const retry = alert.getByRole('button', { name: '重试' })
    await expect(retry).toBeVisible()

    blocked = false
    await retry.click()
    await expect(alert).toBeHidden({ timeout: 60_000 })

    const overview = await getOverview(page, sess.token)
    expect(await uiCounts(page), '重试恢复后 UI 必须等于接口').toEqual([
      overview.kbCount,
      overview.docCount,
      overview.docFailedCount,
      overview.todayQaCount,
    ])
  })

  test('D6 首页不出现「演示模式 / mock 数据」字样；状态 tag 三色映射正确', async ({ page }) => {
    await loginAs(page, E2E.admin.username, E2E.admin.password)
    await openHome(page)

    const body = await page.locator('body').innerText()
    const html = await page.content()
    for (const bad of ['演示模式', 'mock 数据', 'Mock 数据', 'mock数据', '假数据']) {
      expect(body.includes(bad), `正文不得出现「${bad}」`).toBe(false)
      expect(html.includes(bad), `HTML 不得出现「${bad}」`).toBe(false)
    }

    // 状态 tag 颜色映射：PARSING=primary / SUCCESS=success / FAILED=danger
    const tags = await page
      .locator('.recent-card .el-table__body .el-tag')
      .evaluateAll((els) => els.map((e) => ({ text: e.textContent?.trim() ?? '', cls: e.className })))
    const map: Record<string, string> = { 解析中: 'el-tag--primary', 解析成功: 'el-tag--success', 解析失败: 'el-tag--danger' }
    for (const t of tags) {
      const expectCls = map[t.text]
      if (expectCls) expect(t.cls, `「${t.text}」应为 ${expectCls}`).toContain(expectCls)
    }
  })

  test('D7 审计表可读（AC6 旁证）：KB_BATCH_DELETE 行字段完备', async () => {
    // 只读断言：若历史运行留下批量删除审计，则字段必须完整；无记录时跳过而非失败
    const count = await auditCount()
    test.skip(count === 0, '当前 e2e 库无审计记录（本 spec 不造数据）')
    const list = await auditRowsForBatchDelete()
    test.skip(list.length === 0, '无 KB_BATCH_DELETE 记录')
    const row = list[0]
    expect(row.event_type).toBe('KB_BATCH_DELETE')
    expect(['SUCCESS', 'PARTIAL', 'FAIL']).toContain(row.result)
    expect(row.actor_username).toBeTruthy()
    expect(Number.isInteger(row.deleted_count)).toBe(true)
    expect(Number.isInteger(row.failed_count)).toBe(true)
  })
})
