import { expect, test } from '@playwright/test'

import {
  batchButton,
  currentRowNames,
  gotoNextPage,
  headerSelectAll,
  loginAs,
  openKnowledge,
  resetData,
  rowCheckbox,
  rows,
  waitLoaded,
} from './support/helpers'

/**
 * AC3：全选只作用于当前页，跨页不保留 selection。
 *
 * 种子 25 条、每页 20：第 1 页 E2E-KB-25…06，第 2 页 E2E-KB-05…01
 * （created_at 全部相同 → 排序靠 id desc 兜底，T5/BD-003 已验证稳定）。
 * 这里真点「下一 页」按钮触发服务端重新取数，验证 load() 后 selection 被清空。
 */
test.beforeAll(async () => {
  await resetData()
})

test('AC3 跨页不保留 selection，全选只作用于当前页', async ({ page }) => {
  await loginAs(page, 'admin', 'admin123')
  await openKnowledge(page, 20)

  const page1Names = await currentRowNames(page)
  expect(page1Names).toHaveLength(20)
  expect(page1Names[0]).toBe('E2E-KB-25')
  expect(page1Names[19]).toBe('E2E-KB-06')

  // --- 第 1 页勾 2 条 → 按钮（2） ---
  await rowCheckbox(page, 0).click()
  await rowCheckbox(page, 1).click()
  await expect(batchButton(page)).toHaveText('批量删除（2）')

  // --- 翻到第 2 页：5 条、selection 清空、按钮 disabled、表头全选未选中 ---
  await gotoNextPage(page)
  await waitLoaded(page, 5)
  const page2Names = await currentRowNames(page)
  expect(page2Names).toEqual(['E2E-KB-05', 'E2E-KB-04', 'E2E-KB-03', 'E2E-KB-02', 'E2E-KB-01'])

  await expect(batchButton(page)).toBeDisabled()
  await expect(batchButton(page)).toHaveText('批量删除')
  await expect(headerSelectAll(page).locator('.el-checkbox__input')).not.toHaveClass(/is-checked/)
  for (let i = 0; i < 5; i++) {
    await expect(rowCheckbox(page, i).locator('.el-checkbox__input')).not.toHaveClass(/is-checked/)
  }

  // --- 第 2 页表头全选：只选中本页 5 条，不是 25、也不是 20 ---
  await headerSelectAll(page).click()
  await expect(batchButton(page)).toHaveText('批量删除（5）')
  await expect(headerSelectAll(page).locator('.el-checkbox__input')).toHaveClass(/is-checked/)
  for (let i = 0; i < 5; i++) {
    await expect(rowCheckbox(page, i).locator('.el-checkbox__input')).toHaveClass(/is-checked/)
  }

  // --- 翻回第 1 页：selection 再次清空（20 条全部未选中、按钮 disabled） ---
  await page.locator('.el-pagination .btn-prev').click()
  await waitLoaded(page, 20)
  expect(await currentRowNames(page)).toEqual(page1Names)
  await expect(batchButton(page)).toBeDisabled()
  await expect(headerSelectAll(page).locator('.el-checkbox__input')).not.toHaveClass(/is-checked/)
  for (let i = 0; i < 20; i++) {
    await expect(rowCheckbox(page, i).locator('.el-checkbox__input')).not.toHaveClass(/is-checked/)
  }
  // 全选第 1 页仍是 20（证明「全选」界定在当前页）
  await headerSelectAll(page).click()
  await expect(batchButton(page)).toHaveText('批量删除（20）')
  await expect(rows(page)).toHaveCount(20)
})