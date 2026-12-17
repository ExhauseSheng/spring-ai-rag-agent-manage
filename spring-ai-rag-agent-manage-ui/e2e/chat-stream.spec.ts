/**
 * P1.1 流式问答浏览器 E2E（G8a 流式渲染/停止生成 + G11b qa_usage 落库）。
 *
 * 环境：Playwright 自动拉起隔离后端 8089（e2e profile / 库 spring_ai_rag_agent_manage_e2e）
 * 与前端 dev 5273（/api 代理到 8089）；绝不触碰用户的 8088 / 5173。
 *
 * 真实链路：真实 Chrome → 5273 → /api 代理 → 8089 → 真实 DeepSeek（deepseek-chat）
 * + 真实 Ollama embedding / Milvus。除创建/清理临时知识库外不改任何业务数据。
 *
 * 预算：本 spec 共 4 个用例，真 DeepSeek 调用 S1=1、S2=1、S3=0（拒答不调模型）、S4=1，共 3 次。
 *
 * 清理：临时知识库 E2E-CHAT-STREAM-KB 在 afterAll 通过管理员接口删除（级联文档/分段/向量）。
 */
import * as fs from 'node:fs'
import * as os from 'node:os'
import * as path from 'node:path'

import { expect, test } from '@playwright/test'
import type { Locator, Page } from '@playwright/test'
import type { RowDataPacket } from 'mysql2/promise'

import { E2E, loginAs, openApp, withDb } from './support/helpers'
import { seed } from './support/seed.mjs'

const TEMP_KB_NAME = 'E2E-CHAT-STREAM-KB'
const TEMP_TXT_NAME = 'e2e-stream-fact.txt'
const PROBE_QUESTION = '星火计划的月球基地代号是什么？'

// 虚构但确定的资料：专有名词用于验证回答确实来自召回，而不是模型常识编造。
const FACT_DOC = [
  '星火计划·月球基地技术要点（内部资料）',
  '1. 星火计划的月球基地代号为 Project-Aurora（极光计划）。',
  '2. 月球基地的生命维持电池型号为 LUNAR-42，设计续航 900 个地球日。',
  '3. 星火计划的通信频段为 437.8 MHz，仅用于地月链路。',
  '4. 星火计划的无人货运飞船代号为 白桦-03。',
  '5. 星火计划由蓝鲸研究院牵头实施。',
].join('\n')

const artifactsDir = process.env.PW_OUTPUT_DIR || path.join(os.tmpdir(), 'spring-ai-rag-e2e-artifacts')
fs.mkdirSync(artifactsDir, { recursive: true })
const evidenceFile = path.join(artifactsDir, 'p1.1-chat-stream-evidence.json')

type ChatMessage = { role: string; content: string }
type QaUsageRow = Record<string, unknown> | null

type StreamLensEvent = { t: number; len: number; text: string }

type Evidence = {
  startedAt: string
  kbId?: string
  s1?: Record<string, unknown>
  s2?: Record<string, unknown>
  s3?: Record<string, unknown>
  s4?: Record<string, unknown>
}
const evidence: Evidence = { startedAt: new Date().toISOString() }

function saveEvidence() {
  fs.writeFileSync(evidenceFile, JSON.stringify(evidence, null, 2), 'utf8')
}

function rawText(value: unknown): string {
  return typeof value === 'string' ? value : ''
}

async function apiJson(page: Page, token: string, method: string, apiPath: string, data?: unknown) {
  const res = await page.request.fetch(apiPath, {
    method,
    headers: { Authorization: `Bearer ${token}` },
    ...(data !== undefined ? { data } : {}),
  })
  const text = await res.text()
  let body: any = null
  try {
    body = text ? JSON.parse(text) : null
  } catch {
    body = { raw: text }
  }
  return { status: res.status(), body }
}

async function removeTempKbIfExists(page: Page, token: string) {
  const existing = await withDb(async (conn) => {
    const [r] = await conn.query<RowDataPacket[]>(
      'SELECT id FROM knowledge_base WHERE name = ?',
      [TEMP_KB_NAME],
    )
    return r.length ? String(r[0].id) : ''
  })
  if (!existing) return
  const deleted = await apiJson(page, token, 'DELETE', `/api/knowledge-bases/${existing}`)
  expect(deleted.status, `删除残留临时知识库 HTTP 状态 body=${JSON.stringify(deleted.body)}`).toBe(200)
}

/** 造一个临时知识库 + 上传一份含确定事实的 txt，等解析成功且向量可召回。 */
async function ensureTempKbAndDoc(page: Page, token: string): Promise<{ kbId: string; docId: string }> {
  await removeTempKbIfExists(page, token)

  const created = await apiJson(page, token, 'POST', '/api/knowledge-bases', {
    name: TEMP_KB_NAME,
    description: 'P1.1 流式问答 E2E 临时知识库（afterAll 删除）',
    defaultStrategy: 'RECURSIVE_SEPARATOR',
    defaultTargetLength: 300,
    defaultOverlap: 0,
    defaultHeadingLevel: 2,
  })
  expect(created.status, `建临时知识库 HTTP 状态 body=${JSON.stringify(created.body)}`).toBe(200)
  expect(created.body?.code, `建临时知识库业务码 body=${JSON.stringify(created.body)}`).toBe(0)
  const kbId = String(created.body.data.id)
  expect(kbId, 'kbId 应为雪花字符串').toMatch(/^\d+$/)

  const upload = await page.request.post(`/api/knowledge-bases/${kbId}/documents`, {
    headers: { Authorization: `Bearer ${token}` },
    multipart: {
      files: {
        name: TEMP_TXT_NAME,
        mimeType: 'text/plain',
        buffer: Buffer.from(FACT_DOC, 'utf8'),
      },
      strategy: 'RECURSIVE_SEPARATOR',
      targetLength: '300',
      overlap: '0',
      headingLevel: '2',
    },
  })
  const uploadText = await upload.text()
  let uploadBody: any = null
  try {
    uploadBody = JSON.parse(uploadText)
  } catch {
    uploadBody = { raw: uploadText }
  }
  expect(upload.status(), `上传 txt HTTP 状态 body=${uploadText}`).toBe(200)
  expect(uploadBody?.code, `上传 txt 业务码 body=${uploadText}`).toBe(0)
  const docId = String(uploadBody.data[0].id)
  expect(docId, 'docId 应为雪花字符串').toMatch(/^\d+$/)

  // 等异步解析成功
  await expect
    .poll(
      async () => {
        const detail = await apiJson(page, token, 'GET', `/api/documents/${docId}`)
        return detail.body?.data?.status
      },
      { timeout: 30_000, message: '文档解析 30s 内应进入 SUCCESS' },
    )
    .toBe('SUCCESS')

  // 等分段全部写入 Milvus（embedded=1 由向量写入成功后置位）
  await expect
    .poll(
      async () =>
        withDb(async (conn) => {
          const [r] = await conn.query<RowDataPacket[]>(
            'SELECT COUNT(*) AS total, SUM(embedded = 1) AS embedded FROM document_chunk WHERE doc_id = ?',
            [docId],
          )
          const total = Number(r[0].total)
          const embedded = Number(r[0].embedded ?? 0)
          return total > 0 && embedded === total ? total : 0
        }),
      { timeout: 45_000, message: '分段向量应全部写入（embedded=1）' },
    )
    .toBeGreaterThan(0)

  // 再用召回测试接口确认 Milvus 已可见（本地 Ollama embedding，不花钱）
  await expect
    .poll(
      async () => {
        const r = await apiJson(page, token, 'POST', `/api/knowledge-bases/${kbId}/recall-test`, {
          question: PROBE_QUESTION,
          topN: 5,
          threshold: 0.3,
        })
        return r.status === 200 && r.body?.code === 0 ? (r.body.data.hits as unknown[]).length : -1
      },
      { timeout: 45_000, message: '召回测试应能命中临时文档分段' },
    )
    .toBeGreaterThan(0)

  return { kbId, docId }
}

async function qaUsageCountBySession(sessionId: string): Promise<number> {
  return withDb(async (conn) => {
    const [r] = await conn.query<RowDataPacket[]>(
      'SELECT COUNT(*) AS n FROM qa_usage WHERE session_id = ?',
      [sessionId],
    )
    return Number(r[0].n)
  })
}

async function latestQaUsage(sessionId: string): Promise<QaUsageRow> {
  return withDb(async (conn) => {
    const [r] = await conn.query<RowDataPacket[]>(
      'SELECT * FROM qa_usage WHERE session_id = ? ORDER BY id DESC LIMIT 1',
      [sessionId],
    )
    if (!r.length) return null
    const row = r[0]
    return {
      id: String(row.id),
      kb_id: String(row.kb_id),
      session_id: row.session_id,
      user_id: row.user_id == null ? null : String(row.user_id),
      model: row.model,
      prompt_tokens: Number(row.prompt_tokens),
      completion_tokens: Number(row.completion_tokens),
      total_tokens: Number(row.total_tokens),
      cache_read_tokens: Number(row.cache_read_tokens),
      cache_write_tokens: Number(row.cache_write_tokens),
      cost_usd: row.cost_usd == null ? null : String(row.cost_usd),
      pricing_phase: row.pricing_phase,
      latency_ms: Number(row.latency_ms),
      partial: Number(row.partial),
      created_at: row.created_at,
    }
  })
}

/** 真实 UI 表单登录（e2e profile 关闭 captcha 校验，占位 4 位即可）。 */
async function realUiLogin(page: Page, username: string, password: string) {
  await openApp(page, '/login')
  await expect(page.locator('img.captcha-img')).toBeVisible({ timeout: 30_000 })
  await page.locator('input[autocomplete="username"]').fill(username)
  await page.locator('input[autocomplete="current-password"]').fill(password)
  await page.locator('input[autocomplete="off"]').fill('ABCD')
  await page.locator('.login-btn').click()
  await expect(page, '真实 UI 登录后应离开 /login').not.toHaveURL(/\/login/, { timeout: 30_000 })
  await expect.poll(() => page.evaluate(() => localStorage.getItem('token'))).toBeTruthy()
}

async function getSessionMessages(page: Page, token: string, kbId: string) {
  const r = await apiJson(page, token, 'GET', `/api/knowledge-bases/${kbId}/chat-session`)
  expect(r.status, 'GET chat-session HTTP 状态').toBe(200)
  expect(r.body?.code, 'GET chat-session 业务码').toBe(0)
  return {
    sessionId: String(r.body.data.sessionId),
    messages: (r.body.data.messages ?? []) as ChatMessage[],
  }
}

/** 读最后一个 assistant 气泡的正文；元素尚未出现时立即返回空串（不干等超时）。 */
async function lastAssistantText(texts: Locator): Promise<string> {
  if ((await texts.count()) === 0) return ''
  try {
    return (await texts.last().innerText({ timeout: 1000 })).trim()
  } catch {
    return ''
  }
}

/**
 * 在页面里安装 MutationObserver：每次「最后一个 assistant 气泡」文本长度变化都记录一条
 * { t, len, text }，用于真正证明 SSE delta 是逐字增量渲染（不靠轮询碰运气）。
 * 必须在发送前安装；记录写入 window.__e2eStreamLens。
 */
async function installStreamObserver(page: Page) {
  await page.evaluate(() => {
    const state = { lens: [] as Array<{ t: number; len: number; text: string }> }
    const w = window as unknown as {
      __e2eStreamLens: typeof state
      __e2eStreamObs: { disconnect: () => void }
    }
    w.__e2eStreamLens = state

    const pickText = (): string => {
      const nodes = document.querySelectorAll('.bubble.assistant .bubble-text')
      if (!nodes.length) return ''
      return (nodes[nodes.length - 1] as HTMLElement).innerText || ''
    }

    let lastLen = -1
    let lastText = ''
    const record = () => {
      const text = pickText().replace(/\s+$/, '')
      const len = text.length
      if (len !== lastLen || text !== lastText) {
        lastLen = len
        lastText = text
        state.lens.push({ t: Date.now(), len, text: text.slice(0, 80) })
      }
    }

    const obs = new MutationObserver(record)
    obs.observe(document.body, { childList: true, subtree: true, characterData: true })
    w.__e2eStreamObs = { disconnect: () => obs.disconnect() }
  })
}

async function readStreamLens(page: Page): Promise<StreamLensEvent[]> {
  const data = await page.evaluate(() => {
    const win = window as unknown as {
      __e2eStreamLens?: { lens: Array<{ t: number; len: number; text: string }> }
    }
    return win.__e2eStreamLens?.lens ?? []
  })
  return data
}

/** 打开 /chat → 下拉选临时库 → 点「新建对话」确保会话为空。 */
async function openChatAndSelectKb(page: Page, kbName: string) {
  await openApp(page, '/chat')
  await expect(page).toHaveURL(/\/chat$/, { timeout: 30_000 })
  const select = page.locator('.side .el-select').first()
  await expect(select).toBeVisible({ timeout: 30_000 })
  await select.click()
  const option = page.locator('.el-select-dropdown__item').filter({ hasText: kbName }).first()
  await expect(option, `知识库下拉应包含 ${kbName}`).toBeVisible({ timeout: 30_000 })
  await option.click()
  await expect(option).toBeHidden({ timeout: 10_000 })
  await expect(select, '下拉应显示选中的临时库').toContainText(kbName)

  // 通过 UI「新建对话」确保会话为空（同时也覆盖该按钮）
  await page.locator('.side .new-chat').click()
  await expect(page.locator('.el-message').filter({ hasText: '已开始新对话' })).toBeVisible({
    timeout: 15_000,
  })
  await expect(page.locator('.message-list .bubble')).toHaveCount(0)
  await expect(page.locator('.message-list .el-empty')).toBeVisible({ timeout: 15_000 })
}

async function clearChatInputAndSend(page: Page, question: string) {
  const textarea = page.locator('.input-row textarea')
  await expect(textarea).toBeEnabled({ timeout: 15_000 })
  await textarea.fill(question)
  const sendBtn = page.getByRole('button', { name: '发送' })
  await expect(sendBtn).toBeEnabled({ timeout: 5_000 })
  await sendBtn.click()
  await expect(
    page.getByRole('button', { name: '停止生成' }),
    '发送后应出现「停止生成」按钮（流进行中）',
  ).toBeVisible({ timeout: 10_000 })
}

test.describe('P1.1 流式问答 E2E（真实 DeepSeek）', () => {
  test.beforeAll(async () => {
    await seed()
    saveEvidence()
  })

  test.afterAll(async ({ request }) => {
    // 清理临时知识库（级联删文档/分段/向量）；qa_usage / 会话行保留作证据
    try {
      const loginResp = await request.post('/api/auth/login', {
        data: { username: E2E.admin.username, password: E2E.admin.password },
      })
      const login = await loginResp.json()
      const token = login?.data?.token
      const existing = await withDb(async (conn) => {
        const [r] = await conn.query<RowDataPacket[]>(
          'SELECT id FROM knowledge_base WHERE name = ?',
          [TEMP_KB_NAME],
        )
        return r.length ? String(r[0].id) : ''
      })
      if (existing && token) {
        await request.delete(`/api/knowledge-bases/${existing}`, {
          headers: { Authorization: `Bearer ${token}` },
        })
      }
    } catch (e) {
      console.error('[p1.1-e2e] cleanup failed:', (e as Error).message)
    }
    saveEvidence()
  })

  test('S1 正常流式：逐字渲染 + 引用 + 会话恰好 2 条 + qa_usage 记 1 条 non-partial', async ({
    page,
    browser,
  }) => {
    const consoleErrors: string[] = []
    const pageErrors: string[] = []
    page.on('console', (msg) => {
      if (msg.type() === 'error') consoleErrors.push(msg.text())
    })
    page.on('pageerror', (e) => pageErrors.push(e.message))

    const sess = await loginAs(page, E2E.admin.username, E2E.admin.password)

    // 真实 UI 表单登录旁证：独立 context，避免复用的 localStorage 把 /login 守卫弹走
    const uiCtx = await browser.newContext({ baseURL: `http://localhost:${E2E.uiPort}` })
    const loginPage = await uiCtx.newPage()
    try {
      await realUiLogin(loginPage, E2E.admin.username, E2E.admin.password)
    } finally {
      await uiCtx.close()
    }

    const { kbId } = await ensureTempKbAndDoc(page, sess.token)
    evidence.kbId = kbId

    const reset = await apiJson(page, sess.token, 'POST', `/api/knowledge-bases/${kbId}/chat-session`)
    expect(reset.status, '新建对话 HTTP 状态').toBe(200)
    const session0 = await getSessionMessages(page, sess.token, kbId)
    expect(session0.messages, '新建对话后历史应为空').toHaveLength(0)
    const qaBefore = await qaUsageCountBySession(session0.sessionId)

    let streamContentType = ''
    page.on('response', (res) => {
      if (res.url().includes('/chat/stream')) {
        streamContentType = res.headers()['content-type'] || ''
      }
    })

    await openChatAndSelectKb(page, TEMP_KB_NAME)
    await expect(page, 'S1 发送前应停留在 /chat 对话页').toHaveURL(/\/chat$/, { timeout: 10_000 })

    // 发送前安装 MutationObserver：记录最后一个 assistant 气泡文本长度的每一次变化
    await installStreamObserver(page)

    // 长问题 → 长回答：稳定产生多个 SSE delta，避免短答 1 个 chunk 到齐导致「逐字渲染」无法观测
    const question =
      '请用不少于 350 字详细说明星火计划的全部要点：月球基地代号、生命维持电池型号及续航、通信频段、无人货运飞船代号以及牵头单位。'
    const t0 = Date.now()
    await clearChatInputAndSend(page, question)

    const assistantTexts = page.locator('.bubble.assistant .bubble-text')
    let streamLens: StreamLensEvent[] = []
    let finalText = ''
    let elapsedMs = 0
    try {
      // 等流结束：SSE 收尾后「停止生成」必须隐藏（P1.1-D1 回归点）
      await expect(page.getByRole('button', { name: '停止生成' })).toBeHidden({ timeout: 60_000 })
      await expect(page.locator('.input-row textarea')).toBeEnabled({ timeout: 15_000 })
      elapsedMs = Date.now() - t0
      finalText = await lastAssistantText(assistantTexts)
      streamLens = await readStreamLens(page)
    } catch (e) {
      // 失败也把关键诊断信息落盘（lens 序列 / 当前 URL / 页面截图线索），便于定位
      streamLens = await readStreamLens(page).catch(() => [])
      finalText = await lastAssistantText(assistantTexts).catch(() => '')
      evidence.s1 = {
        failedAt: new Date().toISOString(),
        pageUrl: page.url(),
        mutationLens: streamLens,
        finalText: finalText.slice(0, 500),
        consoleErrors: consoleErrors.slice(0, 10),
        pageErrors,
      }
      saveEvidence()
      throw e
    }

    const citationItems = page.locator('.bubble.assistant .citation-item')
    const citationCount = await citationItems.count()
    if (citationCount > 0) {
      await expect(citationItems.first()).toBeVisible()
      await expect(citationItems.first()).toContainText(TEMP_TXT_NAME)
    }
    const refusalClass = await page
      .locator('.bubble.assistant')
      .last()
      .evaluate((el) => el.classList.contains('refusal'))

    // 等会话落库（stream 完成回调写库与 done 事件先后可能有毫秒级差）
    await expect
      .poll(async () => (await getSessionMessages(page, sess.token, kbId)).messages.length, {
        timeout: 15_000,
      })
      .toBe(2)
    const session = await getSessionMessages(page, sess.token, kbId)
    const qaAfter = await qaUsageCountBySession(session.sessionId)
    const usage = await latestQaUsage(session.sessionId)

    // MutationObserver 记录的长度序列：取正长度并去掉相邻重复（保留真实每次长度变化）
    const positiveLens: StreamLensEvent[] = []
    for (const item of streamLens) {
      if (item.len <= 0) continue
      if (positiveLens.length && positiveLens[positiveLens.length - 1].len === item.len) continue
      positiveLens.push(item)
    }
    const distinctPositiveLengths = Array.from(new Set(positiveLens.map((s) => s.len)))

    evidence.s1 = {
      sessionId: session.sessionId,
      qaUsageBefore: qaBefore,
      qaUsageAfter: qaAfter,
      question,
      mutationLens: streamLens,
      distinctPositiveLengths,
      finalLen: finalText.length,
      finalText: finalText.slice(0, 500),
      citations: citationCount,
      refusal: refusalClass,
      sessionMessages: session.messages,
      qaUsage: usage,
      elapsedMs,
      sseContentType: streamContentType,
      consoleErrors: consoleErrors.slice(0, 10),
      pageErrors,
    }
    saveEvidence()

    expect(session.messages, `完成一轮后会话应恰好 user+assistant 2 条：${JSON.stringify(session.messages)}`).toHaveLength(2)
    expect(session.messages[0].role).toBe('user')
    expect(session.messages[0].content).toBe(question)
    expect(session.messages[1].role).toBe('assistant')
    expect(session.messages[1].content.trim().length).toBeGreaterThan(0)

    expect(
      distinctPositiveLengths.length,
      `MutationObserver 应观测到至少 2 次不同的中间长度（逐字增量渲染）；实际 distinct=${JSON.stringify(distinctPositiveLengths)} lens=${JSON.stringify(streamLens.map((s) => s.len))}`,
    ).toBeGreaterThanOrEqual(2)
    expect(
      distinctPositiveLengths.some((len) => len < finalText.length),
      `应存在严格小于最终长度的中间态（证明不是一步整段渲染）；finalLen=${finalText.length} distinct=${JSON.stringify(distinctPositiveLengths)}`,
    ).toBe(true)
    expect(finalText.length, '最终回答应非空').toBeGreaterThan(0)
    expect(finalText, '回答应包含资料中的基地代号（证明真召回）').toMatch(/Project-Aurora|极光/)
    expect(rawText(streamContentType), 'SSE content-type 应为 text/event-stream').toMatch(
      /text\/event-stream/i,
    )
    expect(refusalClass, '正常回答不应是拒答气泡').toBe(false)

    expect(qaAfter - qaBefore, 'S1 正常完成应恰好新增 1 条 qa_usage').toBe(1)
    expect(usage, '应能查到该 session 的 qa_usage 行').not.toBeNull()
    expect(Number(usage!.partial), '正常完成 partial=0').toBe(0)
    expect(Number(usage!.total_tokens), 'total_tokens > 0').toBeGreaterThan(0)
    expect(Number(usage!.completion_tokens), 'completion_tokens > 0').toBeGreaterThan(0)
    expect(String(usage!.model), 'model 应为 deepseek 系').toMatch(/deepseek/i)

    expect(consoleErrors, `页面不应有 console error：${consoleErrors.join(' | ')}`).toEqual([])
    expect(pageErrors, `页面不应有未捕获异常：${pageErrors.join(' | ')}`).toEqual([])
  })

  test('S2 停止生成：abort 后界面恢复 + 部分输出保留 + qa_usage partial=1 + 会话不重复', async ({
    page,
  }) => {
    const consoleErrors: string[] = []
    const pageErrors: string[] = []
    page.on('console', (msg) => {
      if (msg.type() === 'error') consoleErrors.push(msg.text())
    })
    page.on('pageerror', (e) => pageErrors.push(e.message))

    const sess = await loginAs(page, E2E.admin.username, E2E.admin.password)
    const kbId = evidence.kbId || (await ensureTempKbAndDoc(page, sess.token)).kbId
    evidence.kbId = kbId

    const reset = await apiJson(page, sess.token, 'POST', `/api/knowledge-bases/${kbId}/chat-session`)
    expect(reset.status, '新建对话 HTTP 状态').toBe(200)
    const session0 = await getSessionMessages(page, sess.token, kbId)
    expect(session0.messages).toHaveLength(0)
    const qaBefore = await qaUsageCountBySession(session0.sessionId)

    await openChatAndSelectKb(page, TEMP_KB_NAME)

    const question =
      '请用不少于 350 字详细说明星火计划的全部要点：月球基地代号、生命维持电池型号及续航、通信频段、无人货运飞船代号以及牵头单位。'
    await clearChatInputAndSend(page, question)

    const assistantTexts = page.locator('.bubble.assistant .bubble-text')
    await expect
      .poll(async () => (await lastAssistantText(assistantTexts)).length, {
        timeout: 20_000,
        intervals: [30, 50, 100],
      })
      .toBeGreaterThanOrEqual(4)

    const stopBtn = page.getByRole('button', { name: '停止生成' })
    await expect(stopBtn, '点停止前流应仍在进行').toBeVisible()
    const textAtStop = await lastAssistantText(assistantTexts)
    await stopBtn.click({ timeout: 3000 })

    await expect(page.getByRole('button', { name: '停止生成' })).toBeHidden({ timeout: 10_000 })
    const textarea = page.locator('.input-row textarea')
    await expect(textarea, '停止后输入框必须恢复可用').toBeEnabled({ timeout: 10_000 })
    await expect(page.locator('.el-message').filter({ hasText: '已停止生成' })).toBeVisible({
      timeout: 10_000,
    })

    // 服务端取消是异步的（下一次写事件失败触发 cancel 回调）→ 轮询 qa_usage 出现 partial=1
    await expect
      .poll(
        async () => {
          const u = await latestQaUsage(session0.sessionId)
          return u ? Number(u.partial) : -1
        },
        { timeout: 20_000, message: '取消后 qa_usage 应出现 partial=1 的行' },
      )
      .toBe(1)

    const qaAfter = await qaUsageCountBySession(session0.sessionId)
    const usage = await latestQaUsage(session0.sessionId)

    await page.waitForTimeout(1000)
    const preservedText = await lastAssistantText(assistantTexts)
    const session = await getSessionMessages(page, sess.token, kbId)

    evidence.s2 = {
      sessionId: session0.sessionId,
      qaUsageBefore: qaBefore,
      qaUsageAfter: qaAfter,
      partialTextAtStop: textAtStop.slice(0, 300),
      preservedText: preservedText.slice(0, 300),
      inputEnabledAfterStop: await textarea.isEnabled(),
      stopButtonGone: true,
      qaUsage: usage,
      sessionMessages: session.messages,
      pageErrors,
      consoleErrors: consoleErrors.slice(0, 10),
    }
    saveEvidence()

    expect(preservedText.length, '停止后已收到的部分输出必须保留').toBeGreaterThanOrEqual(
      textAtStop.length,
    )
    expect(qaAfter - qaBefore, '取消应恰好新增 1 条 qa_usage（partial=1）').toBe(1)
    expect(usage, '应能查到 partial 行').not.toBeNull()
    expect(Number(usage!.partial), '取消记录 partial 必须为 1').toBe(1)

    const assistantMsgs = session.messages.filter((m) => m.role === 'assistant')
    const userMsgs = session.messages.filter((m) => m.role === 'user')
    expect(
      assistantMsgs.length,
      `取消后 session 不得重复落多条 assistant：${JSON.stringify(session.messages)}`,
    ).toBeLessThanOrEqual(1)
    expect(
      userMsgs.length,
      `取消后 session 的 user 消息不应重复：${JSON.stringify(session.messages)}`,
    ).toBeLessThanOrEqual(1)

    expect(consoleErrors, `停止生成不应产生 console error：${consoleErrors.join(' | ')}`).toEqual([])
    expect(pageErrors, `停止生成不应产生页面异常：${pageErrors.join(' | ')}`).toEqual([])
  })

  test('S3 拒答：固定话术 + refusal 气泡 + 无引用 + qa_usage 不增（不调 LLM）', async ({ page }) => {
    const sess = await loginAs(page, E2E.admin.username, E2E.admin.password)
    const kbId = evidence.kbId || (await ensureTempKbAndDoc(page, sess.token)).kbId
    evidence.kbId = kbId

    // 先在本地 embedding 的召回接口里挑一个最高分 < 0.5 的无关问题（不花钱），
    // 保证测的是「拒答路径」而不是「阈值边缘的召回问题」。
    const candidates = [
      '法国波尔多红酒的酿造工艺分为哪几个步骤？',
      '2024 年欧洲杯决赛的比分是多少？',
      '如何用烤箱制作戚风蛋糕？',
    ]
    let noAnswerQuestion = candidates[0]
    let lowestTopScore = Number.POSITIVE_INFINITY
    const probeScores: Record<string, number> = {}
    for (const q of candidates) {
      const r = await apiJson(page, sess.token, 'POST', `/api/knowledge-bases/${kbId}/recall-test`, {
        question: q,
        topN: 3,
        threshold: 0.0,
      })
      if (r.status !== 200 || r.body?.code !== 0) continue
      const hits = r.body.data.hits as Array<{ score: number }>
      const top = hits.length ? Math.max(...hits.map((h) => Number(h.score))) : 0
      probeScores[q] = top
      if (top < lowestTopScore) {
        lowestTopScore = top
        noAnswerQuestion = q
      }
    }
    expect(
      lowestTopScore,
      `候选拒答题在 0.50 阈值下仍可能命中，无法干净测拒答：${JSON.stringify(probeScores)}`,
    ).toBeLessThan(0.5)

    const reset = await apiJson(page, sess.token, 'POST', `/api/knowledge-bases/${kbId}/chat-session`)
    expect(reset.status, '新建对话 HTTP 状态').toBe(200)
    const session0 = await getSessionMessages(page, sess.token, kbId)
    expect(session0.messages).toHaveLength(0)
    const qaBefore = await qaUsageCountBySession(session0.sessionId)

    await openChatAndSelectKb(page, TEMP_KB_NAME)

    await clearChatInputAndSend(page, noAnswerQuestion)
    await expect(page.getByRole('button', { name: '停止生成' })).toBeHidden({ timeout: 30_000 })
    await expect(page.locator('.input-row textarea')).toBeEnabled({ timeout: 15_000 })

    const assistant = page.locator('.bubble.assistant').last()
    const answer = (await assistant.locator('.bubble-text').innerText()).trim()
    const refusalClass = await assistant.evaluate((el) => el.classList.contains('refusal'))
    const citationCount = await assistant.locator('.citation-item').count()

    await expect
      .poll(async () => (await getSessionMessages(page, sess.token, kbId)).messages.length, {
        timeout: 10_000,
      })
      .toBe(2)
    const session = await getSessionMessages(page, sess.token, kbId)
    const qaAfter = await qaUsageCountBySession(session.sessionId)

    evidence.s3 = {
      sessionId: session.sessionId,
      question: noAnswerQuestion,
      probeTopScores: probeScores,
      answer: answer.slice(0, 300),
      refusalFlag: refusalClass,
      citationCount,
      qaUsageBefore: qaBefore,
      qaUsageAfter: qaAfter,
      sessionMessages: session.messages,
    }
    saveEvidence()

    expect(answer, '拒答应展示固定话术').toContain('知识库中未找到相关内容')
    expect(refusalClass, '拒答气泡应有 refusal class').toBe(true)
    expect(citationCount, '拒答不应有引用').toBe(0)
    expect(qaAfter, '拒答不调 LLM，qa_usage 不得增加').toBe(qaBefore)
    expect(session.messages, '拒答仍应写入 user+assistant 2 条历史').toHaveLength(2)
    expect(session.messages[0].role).toBe('user')
    expect(session.messages[0].content).toBe(noAnswerQuestion)
    expect(session.messages[1].role).toBe('assistant')
    expect(session.messages[1].content).toContain('知识库中未找到相关内容')
  })

  test('S4 老接口不回退：POST /chat 非流式 code=0 + 会话 2 条 + qa_usage 记 1 条 partial=0', async ({
    page,
  }) => {
    const sess = await loginAs(page, E2E.admin.username, E2E.admin.password)
    const kbId = evidence.kbId || (await ensureTempKbAndDoc(page, sess.token)).kbId
    evidence.kbId = kbId

    const reset = await apiJson(page, sess.token, 'POST', `/api/knowledge-bases/${kbId}/chat-session`)
    expect(reset.status, '新建对话 HTTP 状态').toBe(200)
    const session0 = await getSessionMessages(page, sess.token, kbId)
    expect(session0.messages).toHaveLength(0)
    const qaBefore = await qaUsageCountBySession(session0.sessionId)

    const res = await page.request.post(`/api/knowledge-bases/${kbId}/chat`, {
      headers: { Authorization: `Bearer ${sess.token}` },
      data: { question: '星火计划的通信频段是多少？' },
    })
    const status = res.status()
    const body = await res.json()
    const session = await getSessionMessages(page, sess.token, kbId)
    const qaAfter = await qaUsageCountBySession(session.sessionId)
    const usage = await latestQaUsage(session.sessionId)

    const citations = (body?.data?.citations ?? []) as Array<Record<string, unknown>>
    evidence.s4 = {
      sessionId: session.sessionId,
      httpStatus: status,
      body: {
        code: body?.code,
        answer_len: body?.data?.answer?.length,
        answer: rawText(body?.data?.answer).slice(0, 300),
        refusal: body?.data?.refusal,
        citations: citations.length,
        firstCitation: citations[0] ?? null,
        sessionId: body?.data?.sessionId,
      },
      qaUsageBefore: qaBefore,
      qaUsageAfter: qaAfter,
      qaUsage: usage,
      sessionMessages: session.messages,
    }
    saveEvidence()

    expect(status, '老 /chat 接口应 HTTP 200').toBe(200)
    expect(body?.code, '老 /chat 接口应 code=0').toBe(0)
    expect(rawText(body?.data?.answer).length, '回答非空').toBeGreaterThan(0)
    expect(rawText(body?.data?.answer), '回答应包含资料中的通信频段').toMatch(/437\.8/)
    expect(body?.data?.refusal, '正常回答 refusal=false').toBe(false)
    expect(body?.data?.sessionId, 'sessionId 应与当前会话一致').toBe(session0.sessionId)
    expect(session.messages, '老接口一轮后会话应恰好 2 条').toHaveLength(2)
    expect(session.messages[0].role).toBe('user')
    expect(session.messages[1].role).toBe('assistant')
    expect(qaAfter - qaBefore, '老接口完成一轮应恰好新增 1 条 qa_usage').toBe(1)
    expect(usage, '应能查到 qa_usage 行').not.toBeNull()
    expect(Number(usage!.partial), '老接口正常完成 partial=0').toBe(0)
    expect(Number(usage!.total_tokens), 'total_tokens > 0').toBeGreaterThan(0)

    if (citations.length > 0) {
      expect(citations[0].filename, '引用文件名应来自临时文档').toBe(TEMP_TXT_NAME)
      expect(typeof citations[0].chunkId, '引用 chunkId 应为字符串（雪花 id 不丢精度）').toBe('string')
      expect(String(citations[0].chunkId)).toMatch(/^\d+$/)
      expect(rawText(citations[0].content), '引用原文应含答案事实').toContain('437.8')
    }
  })
})
