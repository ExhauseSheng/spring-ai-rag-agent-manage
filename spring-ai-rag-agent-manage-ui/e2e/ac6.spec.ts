import { expect, test } from '@playwright/test'
import type { RowDataPacket } from 'mysql2/promise'

import {
  auditCount,
  kbExists,
  kbIdByName,
  latestAuditRow,
  loginAs,
  openKnowledge,
  resetData,
  rowCheckbox,
  withDb,
} from './support/helpers'

/**
 * AC6：一次批量删除只落 1 条 audit_log，字段完整且正确
 * （event_type / actor / target_type / target_ids / result / deleted_count /
 *  failed_count / fail_detail / ip / cost_ms）。
 *
 * 场景 A（SUCCESS）：真勾 3 条 → 真点确认 → 审计 +1（不是 +3），deleted_count=3。
 * 场景 B（PARTIAL）：一条存在 + 一条不存在 → 整体 200/code=0，result=PARTIAL，
 *   deleted=1、failed=1、fail_detail 含缺失 id；存在的库真被删（逐条独立事务）。
 */
test.beforeAll(async () => {
  await resetData()
})

test('AC6 audit_log：SUCCESS 整批 1 条 + PARTIAL 逐条尽力', async ({ page }) => {
  const beforeCount = await auditCount()
  const targetIds = [
    await kbIdByName('E2E-KB-25'),
    await kbIdByName('E2E-KB-24'),
    await kbIdByName('E2E-KB-23'),
  ]

  await loginAs(page, 'admin', 'admin123')
  await openKnowledge(page, 20)

  // ---- 场景 A：真勾 3 条 + 真点确认删除 ----
  for (const i of [0, 1, 2]) {
    await rowCheckbox(page, i).click()
  }
  await page.getByRole('button', { name: /^批量删除/ }).click()
  const dialog = page.locator('.el-message-box')
  await expect(dialog).toBeVisible()
  await expect(dialog.locator('.el-message-box__message')).toContainText('确认删除选中的 3 个知识库？')
  await dialog.getByRole('button', { name: '确定' }).click()
  await expect(dialog).toBeHidden()
  await expect(page.locator('.el-message').filter({ hasText: '已删除 3 个' })).toBeVisible()
  await expect(page.locator('.pager')).toContainText('共 22 条')
  await expect(page.locator('.el-loading-mask')).toHaveCount(0)

  // ---- DB 断言：整批只 +1 条审计 ----
  expect((await auditCount()) - beforeCount, '整批 3 条删除只应新增 1 条审计').toBe(1)

  const row = await latestAuditRow()
  expect(row.event_type).toBe('KB_BATCH_DELETE')
  expect(row.target_type).toBe('KNOWLEDGE_BASE')
  expect(row.result).toBe('SUCCESS')
  expect(row.deleted_count).toBe(3)
  expect(row.failed_count).toBe(0)
  expect(row.fail_detail).toBeNull()
  expect(row.actor_username).toBe('admin')
  expect(row.actor_role).toBe('ADMIN')
  expect(row.actor_id, 'actor_id 应记录操作人').toBeTruthy()
  expect(row.ip, 'ip 应记录（getRemoteAddr）').toBeTruthy()
  expect(row.cost_ms, 'cost_ms 应为非负整数').toBeGreaterThanOrEqual(0)

  const recordedIds = (JSON.parse(row.target_ids || '[]') as unknown[]).map(String)
  expect(recordedIds).toHaveLength(3)
  expect([...recordedIds].sort()).toEqual([...targetIds].sort())

  for (const id of targetIds) {
    expect(await kbExists(id), `知识库 ${id} 应已删除`).toBe(false)
    const orphanAuth = await orphanCount('kb_authorization', 'kb_id', id)
    expect(orphanAuth, 'kb_authorization 不应残留').toBe(0)
  }

  // ---- 场景 B：PARTIAL（1 条存在 + 1 条不存在）----
  const beforePartial = await auditCount()
  const aliveId = await kbIdByName('E2E-KB-22')
  const ghostId = '910000000000000999'

  const adminToken = await page.evaluate(() => localStorage.getItem('token'))
  const resp = await page.request.post('/api/knowledge-bases/batch-delete', {
    headers: { Authorization: `Bearer ${adminToken}`, 'Content-Type': 'application/json' },
    data: { ids: [aliveId, ghostId] },
  })
  expect(resp.status(), '部分失败整体仍 HTTP 200').toBe(200)
  const body = await resp.json()
  expect(body.code, '部分失败整体仍 code=0').toBe(0)
  expect(body.data.requested).toBe(2)
  expect(body.data.deleted).toBe(1)
  expect(body.data.failures).toHaveLength(1)
  expect(String(body.data.failures[0].id)).toBe(ghostId)
  expect(body.data.failures[0].code).toBe(404)

  expect((await auditCount()) - beforePartial).toBe(1)
  const partial = await latestAuditRow()
  expect(partial.event_type).toBe('KB_BATCH_DELETE')
  expect(partial.result).toBe('PARTIAL')
  expect(partial.deleted_count).toBe(1)
  expect(partial.failed_count).toBe(1)
  expect(partial.fail_detail).toBeTruthy()
  const failDetail = JSON.parse(partial.fail_detail || '[]') as Array<{ id: unknown }>
  expect(failDetail).toHaveLength(1)
  expect(String(failDetail[0].id)).toBe(ghostId)

  // 存在的库真被删（独立事务已提交），不存在的库只进 failures
  expect(await kbExists(aliveId)).toBe(false)
})

async function orphanCount(table: string, column: string, id: string): Promise<number> {
  return withDb(async (conn) => {
    const [r] = await conn.query<RowDataPacket[]>(
      `SELECT COUNT(*) AS n FROM ${table} WHERE ${column} = ?`,
      [id],
    )
    return Number(r[0].n)
  })
}