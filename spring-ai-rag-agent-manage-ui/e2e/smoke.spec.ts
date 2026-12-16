import { expect, test } from '@playwright/test'

import { openApp, openKnowledge, resetData } from './support/helpers'

/**
 * T8 冒烟：证明 E2E harness 端到端可用（真实浏览器 + 真实后端 + 真实前端代理）。
 * - e2e profile captcha=false：页面仍拉取验证码图，但任意 4 位输入即被后端忽略
 * - 种子由 seed.setup.ts 提供（25 个知识库，admin/admin123）
 *
 * T9：冒烟与 AC 用例共享同一个 e2e 库，且按文件名排在 ac*.spec.ts 之后执行；
 * 为保证「单跑 / 全跑 / 重复跑」结果一致，这里自行重建一次种子（幂等）。
 */
test.beforeAll(async () => {
  await resetData()
})

test('harness: admin 登录 + 知识库列表渲染', async ({ page }) => {
  await openApp(page, '/login')

  // 验证码图正常加载（证明前端 5273 → proxy → 8089 全链路通）
  await expect(page.locator('img.captcha-img')).toBeVisible()

  await page.locator('input[autocomplete="username"]').fill('admin')
  await page.locator('input[autocomplete="current-password"]').fill('admin123')
  // e2e profile 关闭 captcha 校验，任意 4 位占位即可
  await page.locator('input[autocomplete="off"]').fill('ABCD')
  await page.locator('.login-btn').click()

  // 登录成功：token 写入 localStorage
  await expect.poll(() => page.evaluate(() => localStorage.getItem('token'))).toBeTruthy()

  // T11：复用 openKnowledge()（commit + locator 等待），不再裸等 .el-table 的 10s 默认超时
  await openKnowledge(page, 20)

  // 种子 25 条、每页 20：首页 20 行，分页器显示总数 25
  await expect(page.locator('.el-table__body tr.el-table__row')).toHaveCount(20)
  await expect(page.getByText('E2E-KB-25', { exact: true })).toBeVisible()
  await expect(page.locator('.pager')).toContainText('共 25 条')
})