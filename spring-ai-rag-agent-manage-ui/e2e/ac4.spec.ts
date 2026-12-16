import { expect, test } from '@playwright/test'

import {
  collectPageRequests,
  collectPageResponses,
  confirmBatchDelete,
  currentRowNames,
  gotoNextPage,
  headerSelectAll,
  loginAs,
  openKnowledge,
  pager,
  resetData,
  rowName,
  rows,
  waitLoaded,
  withDb,
} from './support/helpers'

/**
 * AC4：删除后列表自动刷新、total 递减；当前页被删空时自动回退到有效末页；
 * 分页请求 page/size 正确；total/current/size 必须是 JSON number（不能是字符串）。
 *
 * 种子 25 条 / 每页 20 → 两页（20 + 5）。
 * 全程真点 UI；网络参数用 page.on('request'/'response') 抓真实请求与响应体。
 *
 * 数据演进（created_at 全同 → 排序 = id desc）：
 *   初始 25：p1=KB-25..06，p2=KB-05..01
 *   删 KB-25 → 24：p1=KB-24..05，p2=KB-04..01
 *   删光 p2（4 条）→ 20：p2 空 → 自动回退 p1=KB-24..05
 */
test.beforeAll(async () => {
  await resetData()
})

test('AC4 total 递减、数值类型、分页参数正确、删空自动回退', async ({ page }) => {
  const requests = collectPageRequests(page)
  const responses = collectPageResponses(page)

  const lastResponse = () => responses.at(-1)
  const lastRequest = () => requests.at(-1) ?? ''

  await loginAs(page, 'admin', 'admin123')
  await openKnowledge(page, 20)

  // --- 初始：25 条，分页器可见，请求 page=1&size=20 ---
  await expect(pager(page)).toContainText('共 25 条')
  expect(lastRequest()).toContain('page=1')
  expect(lastRequest()).toContain('size=20')

  // total/current/size 必须是 JSON number（若退化成字符串，这里必失败）
  await expect.poll(() => lastResponse()?.records).toBe(20)
  const first = lastResponse()!
  expect(typeof first.total, 'total 必须是 JSON number').toBe('number')
  expect(typeof first.current, 'current 必须是 JSON number').toBe('number')
  expect(typeof first.size, 'size 必须是 JSON number').toBe('number')
  expect(first.total).toBe(25)
  expect(first.current).toBe(1)
  expect(first.size).toBe(20)

  // --- 删 1 条（首行 E2E-KB-25）：列表自动重载，total 25 → 24，仍 page=1 ---
  expect(await rowName(page, 0)).toBe('E2E-KB-25')
  await confirmBatchDelete(page, [0])
  await expect(pager(page)).toContainText('共 24 条', { timeout: 20_000 })
  await waitLoaded(page, 20)
  await expect.poll(() => lastResponse()?.total).toBe(24)
  expect(lastResponse()!.current).toBe(1)
  expect(typeof lastResponse()!.total).toBe('number')
  // 列表已刷新：首行变 E2E-KB-24，被删项从 UI 消失
  await expect.poll(() => rowName(page, 0)).toBe('E2E-KB-24')
  await expect(page.getByText('E2E-KB-25', { exact: true })).toHaveCount(0)
  expect(lastRequest()).toContain('page=1')
  expect(lastRequest()).toContain('size=20')

  // --- 翻到第 2 页：4 条；请求必须 page=2&size=20，total 仍 24 ---
  await gotoNextPage(page)
  await expect.poll(() => lastResponse()?.current).toBe(2)
  await waitLoaded(page, 4)
  expect(lastRequest()).toContain('page=2')
  expect(lastRequest()).toContain('size=20')
  expect(lastResponse()!.total).toBe(24)
  expect(lastResponse()!.records).toBe(4)
  expect(await currentRowNames(page)).toEqual([
    'E2E-KB-04',
    'E2E-KB-03',
    'E2E-KB-02',
    'E2E-KB-01',
  ])

  // --- 删空第 2 页（4 条）→ 24-4=20 → p2 空 → 自动回退 p1 ---
  const beforeFallback = requests.length
  await headerSelectAll(page).click()
  await expect(page.getByRole('button', { name: /^批量删除/ })).toHaveText('批量删除（4）')
  await page.getByRole('button', { name: /^批量删除/ }).click()
  const dialog = page.locator('.el-message-box')
  await expect(dialog).toBeVisible()
  await expect(dialog.locator('.el-message-box__message')).toContainText('确认删除选中的 4 个知识库？')
  await dialog.getByRole('button', { name: '确定' }).click()
  await expect(dialog).toBeHidden()

  // 回退结果：表格 20 行、首行 E2E-KB-24、末行 E2E-KB-05
  await expect.poll(() => rows(page).count(), { timeout: 20_000 }).toBe(20)
  await expect(page.locator('.el-loading-mask')).toHaveCount(0)
  await expect.poll(() => rowName(page, 0), { timeout: 20_000 }).toBe('E2E-KB-24')
  const names = await currentRowNames(page)
  expect(names).toHaveLength(20)
  expect(names[19]).toBe('E2E-KB-05')
  for (const gone of ['E2E-KB-01', 'E2E-KB-02', 'E2E-KB-03', 'E2E-KB-04']) {
    await expect(page.getByText(gone, { exact: true })).toHaveCount(0)
  }

  // 回退证据：删空后先请求 page=2（拿到空 records），再自动请求 page=1
  const afterFallback = requests.slice(beforeFallback)
  expect(afterFallback.length, '删空后应至少有两次分页请求（page=2 → page=1）')
    .toBeGreaterThanOrEqual(2)
  expect(afterFallback[0]).toContain('page=2')
  expect(afterFallback[afterFallback.length - 1]).toContain('page=1')

  await expect.poll(() => lastResponse()?.current).toBe(1)
  expect(lastResponse()!.total).toBe(20)
  expect(lastResponse()!.records).toBe(20)
  expect(typeof lastResponse()!.total).toBe('number')

  // total 恰好 20 → 分页器隐藏（v-if="total > PAGE_SIZE"）：回退到有效末页的直接证据
  await expect(pager(page)).toHaveCount(0)

  // --- DB 对账：剩 20 行，与 UI total 一致，无残留 ---
  const dbCount = await withDb(async (conn) => {
    const [r] = await conn.query('SELECT COUNT(*) AS n FROM knowledge_base')
    return Number((r as Array<{ n: number }>)[0].n)
  })
  expect(dbCount, 'DB 剩余知识库数应与 UI total 一致').toBe(20)
})