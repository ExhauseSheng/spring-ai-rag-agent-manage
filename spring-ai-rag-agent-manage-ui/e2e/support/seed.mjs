/**
 * E2E 数据种子（T8 基建，供 Codex 的 AC 用例调用）
 *
 * 可重复执行：每次先清理再写入；可清理：`npm run e2e:clean`。
 *
 * 数据契约：
 * - 管理员：admin / admin123（e2e profile 的 AdminBootstrapRunner 创建；脚本会等待就绪）
 * - 普通用户：e2e_user / pass1234（role=USER）
 * - 知识库：25 个，名称 E2E-KB-01..E2E-KB-25，created_at 强制同为 2026-01-01 00:00:00
 *   （配合 page() 的 created_at desc, id desc，可稳定验证跨页与同秒排序）
 * - 普通用户被授权 E2E-KB-01..05，用于 AC5 的可见性/权限用例
 *
 * 环境变量（均有默认值）：
 *   E2E_BASE_URL=http://localhost:8089
 *   E2E_DB_HOST=127.0.0.1 E2E_DB_PORT=3306 E2E_DB_USER=root E2E_DB_PASSWORD=root
 *   E2E_DB_NAME=spring_ai_rag_agent_manage_e2e
 *   E2E_ADMIN_PASSWORD=admin123 E2E_USER_PASSWORD=pass1234
 */
import path from 'node:path'
import { fileURLToPath } from 'node:url'

import mysql from 'mysql2/promise'

const BASE_URL = process.env.E2E_BASE_URL || 'http://localhost:8089'
const DB = {
  host: process.env.E2E_DB_HOST || '127.0.0.1',
  port: Number(process.env.E2E_DB_PORT || 3306),
  user: process.env.E2E_DB_USER || 'root',
  password: process.env.E2E_DB_PASSWORD || 'root',
  database: process.env.E2E_DB_NAME || 'spring_ai_rag_agent_manage_e2e',
}
const ADMIN = { username: 'admin', password: process.env.E2E_ADMIN_PASSWORD || 'admin123' }
const USER = {
  username: 'e2e_user',
  password: process.env.E2E_USER_PASSWORD || 'pass1234',
  nickname: 'E2E 普通用户',
  role: 'USER',
}
const KB_COUNT = 25
const KB_ID_BASE = 910000000000000000n
const AUTH_ID_BASE = 920000000000000000n
const KB_CREATED_AT = '2026-01-01 00:00:00'

const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms))

async function jsonFetch(apiPath, options = {}) {
  const res = await fetch(BASE_URL + apiPath, {
    ...options,
    headers: { 'Content-Type': 'application/json', ...(options.headers || {}) },
  })
  const text = await res.text()
  let body = null
  try {
    body = text ? JSON.parse(text) : null
  } catch {
    body = { raw: text }
  }
  return { status: res.status, body }
}

/** 等待 e2e 后端就绪且 admin 已由 bootstrap 建好；返回 { token, user }。 */
async function loginAdmin() {
  let lastError = null
  for (let attempt = 0; attempt < 120; attempt++) {
    try {
      const { status, body } = await jsonFetch('/api/auth/login', {
        method: 'POST',
        body: JSON.stringify(ADMIN),
      })
      if (status === 200 && body?.code === 0) {
        return body.data
      }
      lastError = new Error(`status=${status} code=${body?.code} message=${body?.message}`)
    } catch (e) {
      lastError = e
    }
    await sleep(1000)
  }
  throw new Error(`e2e 后端未就绪或 admin 登录失败（${BASE_URL}）：${lastError?.message}`)
}

async function connectDb() {
  let lastError = null
  for (let attempt = 0; attempt < 60; attempt++) {
    try {
      const conn = await mysql.createConnection(DB)
      // 等 Flyway 建表完成
      await conn.query('SELECT 1 FROM knowledge_base LIMIT 1')
      return conn
    } catch (e) {
      lastError = e
      await sleep(1000)
    }
  }
  throw new Error(
    `e2e 数据库未就绪（${DB.host}:${DB.port}/${DB.database}）：${lastError?.message}`,
  )
}

/** 清理全部业务数据；保留 admin（bootstrap 账号）。 */
async function clearBusinessData(conn) {
  // 顺序：先子表后主表（当前 schema 无物理外键，顺序仍保持清晰）
  for (const table of [
    'audit_log',
    'document_chunk',
    'document',
    'kb_authorization',
    'kb_qa_config',
    'knowledge_base',
  ]) {
    await conn.query(`DELETE FROM ${table}`)
  }
  await conn.query("DELETE FROM sys_user WHERE role <> 'ADMIN'")
}

/** 建种子数据并返回摘要（幂等：先清后建）。 */
export async function seed() {
  const admin = await loginAdmin()
  const adminId = String(admin.user.id)
  const conn = await connectDb()
  try {
    await clearBusinessData(conn)

    const created = await jsonFetch('/api/users', {
      method: 'POST',
      headers: { Authorization: `Bearer ${admin.token}` },
      body: JSON.stringify(USER),
    })
    let userId
    if (created.status === 200 && created.body?.code === 0) {
      userId = String(created.body.data.id)
    } else {
      const listed = await jsonFetch('/api/users', {
        headers: { Authorization: `Bearer ${admin.token}` },
      })
      const found = (listed.body?.data || []).find((u) => u.username === USER.username)
      if (!found) {
        throw new Error(`创建 e2e 普通用户失败：${JSON.stringify(created.body)}`)
      }
      userId = String(found.id)
    }

    // 25 个知识库：ID/created_at 显式指定，created_at 同秒以覆盖排序兜底
    for (let i = 1; i <= KB_COUNT; i++) {
      const seq = String(i).padStart(2, '0')
      await conn.query(
        'INSERT INTO knowledge_base (id, name, description, created_by, created_at) VALUES (?, ?, ?, ?, ?)',
        [String(KB_ID_BASE + BigInt(i)), `E2E-KB-${seq}`, `E2E seed ${seq}`, adminId, KB_CREATED_AT],
      )
    }

    // 普通用户授权前 5 个库
    for (let i = 1; i <= 5; i++) {
      await conn.query(
        'INSERT INTO kb_authorization (id, kb_id, user_id) VALUES (?, ?, ?)',
        [String(AUTH_ID_BASE + BigInt(i)), String(KB_ID_BASE + BigInt(i)), userId],
      )
    }

    return {
      baseUrl: BASE_URL,
      admin: { id: adminId, username: ADMIN.username },
      user: { id: userId, username: USER.username, password: USER.password },
      knowledgeBases: {
        count: KB_COUNT,
        names: `E2E-KB-01..E2E-KB-${String(KB_COUNT).padStart(2, '0')}`,
        ids: `${KB_ID_BASE + 1n}..${KB_ID_BASE + BigInt(KB_COUNT)}`,
        createdAt: KB_CREATED_AT,
        authorizedToUser: 'E2E-KB-01..E2E-KB-05',
      },
    }
  } finally {
    await conn.end()
  }
}

/** 清理种子数据（保留 admin），用于测试后或手工重置。 */
export async function clean() {
  const conn = await connectDb()
  try {
    await clearBusinessData(conn)
    return { cleaned: true, database: DB.database }
  } finally {
    await conn.end()
  }
}

const invokedPath = process.argv[1] ? path.resolve(process.argv[1]) : ''
if (invokedPath === fileURLToPath(import.meta.url)) {
  const run = process.argv[2] === 'clean' ? clean() : seed()
  run
    .then((summary) => {
      console.log(`[e2e] ${process.argv[2] === 'clean' ? 'clean' : 'seed'} ok`)
      console.log(JSON.stringify(summary, null, 2))
    })
    .catch((error) => {
      console.error('[e2e] failed:', error.message)
      process.exit(1)
    })
}