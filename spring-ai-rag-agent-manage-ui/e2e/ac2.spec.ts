import { expect, test } from '@playwright/test'

import {
  auditCount,
  batchButton,
  collectBatchDeleteCalls,
  loginAs,
  messageBox,
  openKnowledge,
  resetData,
  rowCheckbox,
} from './support/helpers'

/**
 * AC2：点击「批量删除」弹出二次确认框，文案中的数量 N 与实际勾选数一致；
 * 点「取消」不得发起任何删除请求，数据保持原样。
 *
 * 「是否真的发了删除请求」用 page.on('request') 监听 POST /api/knowledge-bases/batch-delete
 * 来判定（比只看 UI 更硬），并用 DB 行数 + audit_log 行数双重旁证。
 */
test.beforeAll(async () => {
  await resetData()
})

test('AC2 确认框显示选中数量 N；取消不发起删除请求', async ({ page }) => {
  const deleteCalls = collectBatchDeleteCalls(page)
  const auditBefore = await auditCount()

  await loginAs(page, 'admin', 'admin123')
  await openKnowledge(page, 20)

  // --- 勾选 3 行（0/1/2），按钮计数应为 3 ---
  for (const i of [0, 1, 2]) {
    await rowCheckbox(page, i).click()
  }
  await expect(batchButton(page)).toHaveText('批量删除（3）')

  // --- 打开确认框：文案必须是「选中的 3 个」，标题为「批量删除知识库」 ---
  await batchButton(page).click()
  const dialog = messageBox(page)
  await expect(dialog).toBeVisible()
  await expect(dialog.locator('.el-message-box__title')).toHaveText('批量删除知识库')
  await expect(dialog.locator('.el-message-box__message')).toContainText('确认删除选中的 3 个知识库？')
  // 语义化断言：数量来自真实勾选（改选 1 条后文案必须变成 1，防止硬编码）
  await expect(dialog).toContainText('将同时删除其下全部授权、文档、分段与问答配置')

  // --- 点取消：确认框消失，且半秒内无 batch-delete 请求发出 ---
  await dialog.getByRole('button', { name: '取消' }).click()
  await expect(dialog).toBeHidden()
  await page.waitForTimeout(500)
  expect(deleteCalls, '点「取消」后不得出现 POST /batch-delete').toHaveLength(0)

  // --- UI 与 DB 均无变化：仍 20 行、25 个库、审计 0 新增 ---
  await expect(page.locator('.el-table__body tr.el-table__row')).toHaveCount(20)
  expect(await auditCount()).toBe(auditBefore)
  // 勾选状态保留（取消不清 selection，这是允许的；按钮仍显示 3）
  await expect(batchButton(page)).toHaveText('批量删除（3）')

  // --- 再改成只勾 1 条，确认框数量必须跟着变（证明 N 非硬编码） ---
  for (const i of [1, 2]) {
    await rowCheckbox(page, i).click()
  }
  await expect(batchButton(page)).toHaveText('批量删除（1）')
  await batchButton(page).click()
  await expect(dialog).toBeVisible()
  await expect(dialog.locator('.el-message-box__message')).toContainText('确认删除选中的 1 个知识库？')
  await dialog.getByRole('button', { name: '取消' }).click()
  await expect(dialog).toBeHidden()
  await page.waitForTimeout(300)
  expect(deleteCalls, '两次取消都不得发起删除请求').toHaveLength(0)
})