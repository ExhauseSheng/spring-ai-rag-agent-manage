import { test } from '@playwright/test'

import { seed } from './support/seed.mjs'

/**
 * E2E setup 项目：在 chromium 用例前重建种子数据。
 * 通过 project dependencies 保证顺序（webServer 已就绪后再执行）。
 */
test('seed e2e data', async () => {
  test.setTimeout(120_000)
  const summary = await seed()
  console.log('[e2e] seed summary:', JSON.stringify(summary))
})