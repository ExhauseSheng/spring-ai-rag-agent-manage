import { expect, test } from '@playwright/test'

import {
  auditCount,
  batchButton,
  kbExists,
  kbIdByName,
  loginAs,
  openApp,
  openKnowledge,
  resetData,
  rowCheckbox,
  rows,
  waitLoaded,
} from './support/helpers'

/**
 * AC5：普通用户不渲染 selection 列 / 批量删除按钮（前端 ADMIN 才渲染），
 *      且即使绕过 UI 直接打接口，POST /batch-delete 也必须 403（不退化成 500）；
 *      管理员同路径正常成功。
 *
 * 两个独立 browser context：page = e2e_user（真实 UI 表单登录），
 * adminPage = admin（隔离会话，避免共享 localStorage 互相污染）。
 */
test.beforeAll(async () => {
  await resetData()
})

test('AC5 普通用户无批量入口且接口 403；管理员正常成功', async ({ page, browser }) => {
  // ---------- 普通用户：真实 UI 表单登录（captcha 在 e2e profile 关闭） ----------
  await openApp(page, '/login')
  await expect(page.locator('img.captcha-img')).toBeVisible()
  await page.locator('input[autocomplete="username"]').fill('e2e_user')
  await page.locator('input[autocomplete="current-password"]').fill('pass1234')
  await page.locator('input[autocomplete="off"]').fill('ABCD')
  await page.locator('.login-btn').click()
  await expect.poll(() => page.evaluate(() => localStorage.getItem('token'))).toBeTruthy()

  // 普通用户只看到被授权的 5 个库（E2E-KB-01..05）
  await openKnowledge(page, 5)
  await expect(page.locator('.pager')).toHaveCount(0) // 5 < 20，无分页
  const visibleNames: string[] = []
  for (let i = 0; i < 5; i++) {
    visibleNames.push((await rows(page).nth(i).locator('td').nth(0).innerText()).trim())
  }
  expect(visibleNames.sort()).toEqual([
    'E2E-KB-01',
    'E2E-KB-02',
    'E2E-KB-03',
    'E2E-KB-04',
    'E2E-KB-05',
  ])

  // 无 selection 列、无批量删除、无新建、无行内 编辑/授权/删除
  await expect(page.locator('.el-table__header .el-checkbox')).toHaveCount(0)
  await expect(batchButton(page)).toHaveCount(0)
  await expect(page.getByRole('button', { name: '新建知识库' })).toHaveCount(0)
  await expect(page.getByRole('button', { name: '删除', exact: true })).toHaveCount(0)
  await expect(page.getByRole('button', { name: '编辑', exact: true })).toHaveCount(0)
  await expect(page.getByRole('button', { name: '授权', exact: true })).toHaveCount(0)
  // 只读入口仍在
  await expect(page.getByRole('button', { name: '查看', exact: true }).first()).toBeVisible()

  // 分页接口的 total 必须只算「权限过滤后的可见数」= 5，且仍是 JSON number（不能是字符串 25）
  const userTokenForTotal = await page.evaluate(() => localStorage.getItem('token'))
  const totalResp = await page.request.get('/api/knowledge-bases/page?page=1&size=20', {
    headers: { Authorization: `Bearer ${userTokenForTotal}` },
  })
  const totalBody = await totalResp.json()
  expect(typeof totalBody.data.total, 'total 必须是 JSON number').toBe('number')
  expect(totalBody.data.total, '普通用户 total 只计授权可见的 5 个，不是全表 25').toBe(5)
  expect(totalBody.data.current).toBe(1)
  expect(totalBody.data.size).toBe(20)
  expect(totalBody.data.records).toHaveLength(5)

  // ---------- 普通用户：绕过 UI 直接打接口 → 403（不是 500） ----------
  const auditBeforeAdmin = await auditCount()
  const userToken = await page.evaluate(() => localStorage.getItem('token'))
  const victimId = await kbIdByName('E2E-KB-01')
  const denied = await page.request.post('/api/knowledge-bases/batch-delete', {
    headers: { Authorization: `Bearer ${userToken}`, 'Content-Type': 'application/json' },
    data: { ids: [victimId] },
  })
  expect(denied.status(), '普通用户批量删除必须 HTTP 403').toBe(403)
  const deniedBody = await denied.json()
  expect(deniedBody.code, '业务码必须 403（不能退化成 500）').toBe(403)
  expect(deniedBody.message).toBe('无权限')
  // 请求确实被拦在业务层之前：库仍存在、无审计新增
  expect(await kbExists(victimId), '403 请求不得真的删除数据').toBe(true)
  expect(await auditCount(), '被 403 拒绝的请求不写审计').toBe(auditBeforeAdmin)

  // ---------- 管理员：UI 删除成功 + 同接口直接成功 ----------
  const adminContext = await browser.newContext()
  const adminPage = await adminContext.newPage()
  await loginAs(adminPage, 'admin', 'admin123')
  await openKnowledge(adminPage, 20)

  await expect(adminPage.locator('.el-table__header .el-checkbox')).toHaveCount(1)
  await expect(batchButton(adminPage)).toBeVisible()
  await expect(batchButton(adminPage)).toBeDisabled()

  // UI 删 1 条（首行 E2E-KB-25）→ 成功提示 + total 25→24
  await rowCheckbox(adminPage, 0).click()
  await expect(batchButton(adminPage)).toHaveText('批量删除（1）')
  await batchButton(adminPage).click()
  const dialog = adminPage.locator('.el-message-box')
  await expect(dialog).toBeVisible()
  await expect(dialog.locator('.el-message-box__message')).toContainText('确认删除选中的 1 个知识库？')
  await dialog.getByRole('button', { name: '确定' }).click()
  await expect(dialog).toBeHidden()
  await expect(adminPage.locator('.el-message').filter({ hasText: '已删除 1 个' })).toBeVisible()
  await expect(adminPage.locator('.pager')).toContainText('共 24 条')
  await waitLoaded(adminPage, 20)

  // UI 已刷新：E2E-KB-25 从列表消失（API 层核对，避免按名取 id 因已删而抛错）
  const adminToken = await adminPage.evaluate(() => localStorage.getItem('token'))
  const listResp = await adminPage.request.get('/api/knowledge-bases/page?page=1&size=100', {
    headers: { Authorization: `Bearer ${adminToken}` },
  })
  const listBody = await listResp.json()
  const names: string[] = listBody.data.records.map((r: { name: string }) => r.name)
  expect(names).not.toContain('E2E-KB-25')
  expect(names).toContain('E2E-KB-01')
  expect(listBody.data.total).toBe(24)

  // 同接口直调：管理员 HTTP 200 + code 0 + deleted=1（差异来自权限，不是接口故障）
  const okId = await kbIdByName('E2E-KB-23')
  const ok = await adminPage.request.post('/api/knowledge-bases/batch-delete', {
    headers: { Authorization: `Bearer ${adminToken}`, 'Content-Type': 'application/json' },
    data: { ids: [okId] },
  })
  expect(ok.status(), '管理员批量删除应 HTTP 200').toBe(200)
  const okBody = await ok.json()
  expect(okBody.code).toBe(0)
  expect(okBody.data.requested).toBe(1)
  expect(okBody.data.deleted).toBe(1)
  expect(okBody.data.failures).toEqual([])

  // 两次成功删除各写 1 条审计（403 那次不写）→ 尝试前 +2
  expect((await auditCount()) - auditBeforeAdmin).toBe(2)

  await adminContext.close()
})