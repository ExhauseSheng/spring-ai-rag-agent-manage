import { expect, test } from '@playwright/test'

import {
  batchButton,
  headerSelectAll,
  loginAs,
  openKnowledge,
  resetData,
  rowCheckbox,
  rows,
} from './support/helpers'

/**
 * AC1：未勾选任何行时「批量删除」按钮 disabled；勾选后变可点，且文案带选中数量。
 *
 * 真实链路：Chrome → 5273 → /api 代理 → 8089 → e2e 独立库（25 条种子）。
 * 断言全部基于真实渲染出的 DOM（disabled 属性 / is-disabled 类 / 文案），
 * 不读取组件内部状态。
 */
test.beforeAll(async () => {
  await resetData()
})

test('AC1 未勾选时批量删除按钮禁用，勾选 1 条后启用', async ({ page }) => {
  await loginAs(page, 'admin', 'admin123')
  await openKnowledge(page, 20)

  // --- 初始态：25 条数据（首页 20 行）、无任何勾选 ---
  await expect(rows(page)).toHaveCount(20)
  const btn = batchButton(page)
  await expect(btn).toBeVisible()
  await expect(btn).toBeDisabled()
  await expect(btn).toHaveClass(/is-disabled/)
  await expect(btn).toHaveText('批量删除')

  // --- 勾选第 1 行：按钮启用、文案带（1）、行 checkbox 呈选中态、表头半选 ---
  await rowCheckbox(page, 0).click()
  await expect(btn).toBeEnabled()
  await expect(btn).toHaveText('批量删除（1）')
  await expect(rowCheckbox(page, 0).locator('.el-checkbox__input')).toHaveClass(/is-checked/)
  await expect(headerSelectAll(page).locator('.el-checkbox__input')).toHaveClass(/is-indeterminate/)

  // --- 再取消该行：按钮回到 disabled、文案复原 ---
  await rowCheckbox(page, 0).click()
  await expect(btn).toBeDisabled()
  await expect(btn).toHaveText('批量删除')
  await expect(rowCheckbox(page, 0).locator('.el-checkbox__input')).not.toHaveClass(/is-checked/)

  // --- 表头全选当前页：按钮（20），证明计数来自真实 selection-change ---
  await headerSelectAll(page).click()
  await expect(btn).toBeEnabled()
  await expect(btn).toHaveText('批量删除（20）')
  await expect(headerSelectAll(page).locator('.el-checkbox__input')).toHaveClass(/is-checked/)
})