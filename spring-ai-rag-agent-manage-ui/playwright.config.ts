import os from 'node:os'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

import { defineConfig, devices } from '@playwright/test'

/**
 * Playwright E2E 基建（T8）：
 * - webServer 自动拉起「隔离后端 8089 + 前端 dev 5273」，绝不占用/重启用户的 8088 / 5173
 * - seed.setup.ts 先建种子数据；chromium 项目依赖它（保证数据就绪后才跑用例）
 * - 浏览器默认用系统 Chrome（channel=chrome），无需下载 Playwright 浏览器；可用 PW_CHANNEL=msedge 切换
 *
 * T11 调整：新增 warmup 项目（真实浏览器预编译全部路由 + 预热后端删除冷路径），消除
 * 「首条用例吃 Vite 冷编译 / Ollama 首次加载」的冷启动 flaky；`openKnowledge` 改用
 * `waitUntil: 'commit'` + locator 断言（DOMContentLoaded 会等 module script 执行完，
 * 慢编译时同样会卡死），不再依赖 load 事件。
 * 可视化：默认【有头】+ slowMo 250ms，能直接看到浏览器操作过程；PW_HEADLESS=1 切无头；
 * PW_VIDEO=on 才录制视频（默认关闭，产物写入 outputDir 即 %TEMP%，不落项目目录）。
 *
 * T9 调整：outputDir 移到系统临时目录。
 * 原因：Vite dev server 监听整个项目根目录，若 trace/截图写在 e2e/.artifacts 内，
 * 录制过程中持续写文件会触发 Vite 整页 reload，导致用例随机失败（实测出现过）。
 */
const here = path.dirname(fileURLToPath(import.meta.url))
const repoRoot = path.resolve(here, '..')
const adminDir = path.join(repoRoot, 'spring-ai-rag-agent-manage-admin')

const E2E_BACKEND_PORT = Number(process.env.E2E_BACKEND_PORT || 8089)
const E2E_UI_PORT = Number(process.env.E2E_UI_PORT || 5273)
const browserChannel = (process.env.PW_CHANNEL || 'chrome') as 'chrome' | 'msedge'
const outputDir = process.env.PW_OUTPUT_DIR || path.join(os.tmpdir(), 'spring-ai-rag-e2e-artifacts')
// 可视化（用户选择：用 Playwright UI Mode 观看，不弹独立 Chrome 抢焦点）
// 默认【无头】运行：不弹窗、不抢焦点，适合平时跑与无人值守。
// 想看操作过程：`npm run e2e:watch`（UI Mode，画面嵌在 Playwright 窗口里，不抢焦点）
// 需要真 Chrome 独立窗口时才用 PW_HEADED=1；PW_SLOWMO=250 可放慢每一步。
const headless = process.env.PW_HEADED !== '1' && process.env.PW_HEADED !== 'true'
const slowMo = Number(process.env.PW_SLOWMO ?? 0)

export default defineConfig({
  testDir: './e2e',
  fullyParallel: false,
  workers: 1,
  forbidOnly: !!process.env.CI,
  retries: 0,
  timeout: 60_000,
  expect: { timeout: 10_000 },
  outputDir,
  reporter: [
    ['list'],
    ['html', { outputFolder: './e2e/.report', open: 'never' }],
  ],
  use: {
    baseURL: `http://localhost:${E2E_UI_PORT}`,
    trace: 'retain-on-failure',
    screenshot: 'only-on-failure',
    // 视频：默认【关闭】（用户明确：不需要录像回看，只要能看到浏览器窗口即可）。
    // 需要录像时用 PW_VIDEO=on，产物写入 outputDir = %TEMP%，不落项目目录；需 npx playwright install ffmpeg。
    // 注意：AC5 在用例内部用 browser.newContext() 开第二个上下文，低内存 + 录像时可能报
    // "Target page, context or browser has been closed"，故默认关闭录像。
    video: (process.env.PW_VIDEO === 'on' ? 'on' : 'off') as 'on' | 'off',
    headless,
    launchOptions: slowMo > 0 ? { slowMo } : {},
  },
  projects: [
    {
      // 预热：用真实浏览器把 Vite 的首屏编译 / 依赖预构建跑完（T11）
      // 必须与 chromium 项目用同一个浏览器通道，否则会去找未安装的 Playwright 内置 Chromium
      name: 'warmup',
      testMatch: /warmup\.setup\.ts/,
      // 预热只需编译与接口预热，不必录像
      use: { ...devices['Desktop Chrome'], channel: browserChannel, video: 'off' },
    },
    {
      name: 'setup',
      testMatch: /seed\.setup\.ts/,
      dependencies: ['warmup'],
    },
    {
      name: 'chromium',
      use: { ...devices['Desktop Chrome'], channel: browserChannel },
      dependencies: ['setup'],
    },
  ],
  webServer: [
    {
      // 隔离后端：application-e2e.yml（8089 / e2e 库 / captcha off）
      command: 'mvn -o -q spring-boot:run',
      cwd: adminDir,
      url: `http://localhost:${E2E_BACKEND_PORT}/api/auth/captcha`,
      reuseExistingServer: false,
      timeout: 180_000,
      env: { ...process.env, SPRING_PROFILES_ACTIVE: 'e2e' },
      stdout: 'pipe',
      stderr: 'pipe',
    },
    {
      // 隔离前端：5273，API 代理指向 8089（默认 8088 行为不变）
      command: `npm run dev -- --port ${E2E_UI_PORT} --strictPort`,
      cwd: here,
      url: `http://localhost:${E2E_UI_PORT}`,
      reuseExistingServer: false,
      timeout: 120_000,
      env: { ...process.env, API_PROXY_TARGET: `http://localhost:${E2E_BACKEND_PORT}` },
      stdout: 'pipe',
      stderr: 'pipe',
    },
  ],
})