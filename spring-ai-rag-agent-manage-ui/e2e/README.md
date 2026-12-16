# E2E 基建与用例（T8 基建 / T9 用例）

Playwright 真实浏览器 E2E 环境。**全部用例都是真浏览器 + 真前端 + 真后端 + 真 DB**，
不 mock 任何接口。

## 隔离性

| 资源 | 用户实例（禁止干扰） | E2E 实例 |
|---|---|---|
| 后端 | 8088 | **8089**（`application-e2e.yml`） |
| 前端 | 5173 | **5273**（`API_PROXY_TARGET=http://localhost:8089`） |
| MySQL | `spring_ai_rag_agent_manage` | **`spring_ai_rag_agent_manage_e2e`** |
| Redis | DB 0 | **DB 2** |
| Milvus | `kb_chunks` | **`kb_chunks_e2e`** |
| 本地存储 | `./data/kb-documents` | **`./target/e2e-storage`** |
| captcha | 开 | **关**（`app.auth.captcha.enabled=false`） |
| 登录限流 | 开 | **关** |

8088 / 5173 不会被启动、重启或占用；Playwright `webServer` 端口固定且 `reuseExistingServer:false`。
`vite.config.ts` 的代理默认值仍是 `http://localhost:8088`，仅 E2E 通过环境变量覆盖。

## 快速开始

```bash
cd spring-ai-rag-agent-manage-ui
npm install

# 可选：下载 Playwright 自带 Chromium；不装也能跑（默认用系统 Chrome）
npm run test:e2e:install

# 自动拉起 8089 后端 + 5273 前端，执行 setup 种子 + 全部用例
npm run test:e2e
```

- 默认浏览器：系统 Chrome（`channel: 'chrome'`）；用 Edge：`PW_CHANNEL=msedge npm run test:e2e`
- 报告：`e2e/.report/index.html`
- 失败截图/trace：**系统临时目录** `%TEMP%\spring-ai-rag-e2e-artifacts\`（`PW_OUTPUT_DIR` 可覆盖）
  - 不放 `e2e/.artifacts/` 的原因：Vite dev server 监听项目根目录，录制过程中持续写文件会触发整页 reload，
    实测导致用例随机失败（T9 修复）
- 单跑某条：`npx playwright test e2e/ac4.spec.ts`
- 用例类型检查：`npx tsc -p e2e/tsconfig.e2e-check.json`

## 观看测试过程（不抢鼠标焦点）

默认 **无头** 运行（不弹窗、不抢焦点）。想看操作过程用 UI Mode：

```bash
npm run e2e:watch            # = playwright test --ui
```

- 画面**嵌在 Playwright 自己的窗口里**，不会弹独立 Chrome 抢焦点，可以边干别的事边看
- 左侧可单跑某条用例；右侧看画面 + 每步 DOM 快照 + 网络 + console，可改定位器重跑

其他开关（按需）：

| 需求 | 命令 |
|---|---|
| 真 Chrome 独立窗口（会抢焦点） | `$env:PW_HEADED=1; npm run test:e2e` |
| 放慢每一步便于肉眼跟踪 | `$env:PW_SLOWMO=250; npm run test:e2e` |
| 录像（默认关；需 `npx playwright install ffmpeg`） | `$env:PW_VIDEO=on; npm run test:e2e` |
| 换 Edge | `$env:PW_CHANNEL='msedge'; npm run test:e2e` |
| 换产物目录 | `$env:PW_OUTPUT_DIR='D:\e2e-artifacts'; npm run test:e2e` |

> 想用真实 Chrome 窗口但完全不打扰当前桌面：按 Win+Ctrl+D 新建一个虚拟桌面，在那边跑 `PW_HEADED=1`。

## 用例清单（T9）

每条用例在自己的 `test.beforeAll` 里重建一次种子（幂等），因此**单跑/全跑/连跑结果一致**。

| 文件 | AC | 关键动作（真点的东西） | 关键断言 |
|---|---|---|---|
| `ac1.spec.ts` | AC1 | 勾选/取消行、点表头全选 | 未勾选时按钮 `disabled` + `is-disabled` 类；勾 1 条后 enabled 且文案 `批量删除（1）`；表头半选 `is-indeterminate` |
| `ac2.spec.ts` | AC2 | 勾 3 条 → 点批量删除 → 点「取消」；再改勾 1 条重复 | 确认框文案含「选中的 3 个」/「选中的 1 个」；`page.on('request')` 证明取消后**零** POST `/batch-delete`；DB 与 UI 均无变化 |
| `ac3.spec.ts` | AC3 | 第 1 页勾 2 条 → 下一页 → 第 2 页全选 → 上一页 | 翻页后按钮回 disabled、表头/行 checkbox 全部未选中；第 2 页全选只计 5；第 1 页全选只计 20 |
| `ac4.spec.ts` | AC4 | 删 1 条 → 翻第 2 页 → 全选删空第 2 页 | `total` 25→24→20 且是 **JSON number**；请求参数 `page=1/2` + `size=20`；删空后先请求 page=2（空）再自动 page=1（回退）；total=20 时分页器隐藏；DB 行数对账 20 |
| `ac5.spec.ts` | AC5 | 以 `e2e_user` 走**真实 UI 表单登录**；再开独立 context 以 admin 操作 | 普通用户无 selection 列/批量按钮/新建/编辑/授权/删除，只见授权的 5 个库；`/page` 的 total=5（只计可见数）且是 number；直调 `/batch-delete` → **HTTP 403 + code 403**（不是 500），数据未删、审计未写；管理员 UI 删除成功 + 直调 200/code=0/deleted=1 |
| `ac6.spec.ts` | AC6 | 真勾 3 条真删；再一次「1 条存在 + 1 条不存在」 | 直连 DB：整批 3 条只新增 **1** 条 audit_log；`event_type=KB_BATCH_DELETE`、`target_type=KNOWLEDGE_BASE`、`result=SUCCESS`、`deleted_count=3`、`failed_count=0`、`fail_detail=null`、actor/ip/cost_ms 齐全、`target_ids` 含被删 3 个 id；PARTIAL 场景 `result=PARTIAL`、`deleted=1`、`failed=1`；级联无残留 |
| `smoke.spec.ts` | 基建冒烟 | 真实 UI 登录（任意 4 位验证码）+ 列表渲染 | 20 行 + `共 25 条` |

## 种子数据契约

`e2e/support/seed.mjs`，幂等（先清理再写入），保留内置 admin：

- 管理员：`admin` / `admin123`（后端 bootstrap 创建）
- 普通用户：`e2e_user` / `pass1234`（role=USER）
- 知识库：25 个，名称 `E2E-KB-01` … `E2E-KB-25`
  - `created_at` 强制同为 `2026-01-01 00:00:00`，用于验证同秒排序 + 跨页（排序靠 `id desc` 兜底）
  - 显式 ID：`910000000000000001` … `910000000000000025`
  - `e2e_user` 被授权 `E2E-KB-01` … `E2E-KB-05`
- 每次 `npm run test:e2e` 前由 setup 项目自动执行一次；每个 spec 也会自行重建

> 雪花 id 是 19 位，DB 断言必须用 `supportBigNumbers: true, bigNumberStrings: true`（`helpers.ts` 已内置），
> 否则 JS 会舍入尾数导致 id 比对失败。

## 手工起停（调试用）

```bash
# 后端（隔离 e2e）
cd spring-ai-rag-agent-manage-admin
mvn -o spring-boot:run -Dspring-boot.run.profiles=e2e

# 前端（另一终端）
cd spring-ai-rag-agent-manage-ui
API_PROXY_TARGET=http://localhost:8089 npm run dev -- --port 5273 --strictPort

# 种子 / 清理
npm run e2e:seed
npm run e2e:clean
```

## 清理

- `npm run e2e:clean`：清空 e2e 库业务表（审计、文档、分段、授权、问答配置、知识库）及非 admin 用户。
- 彻底重置可手工 `DROP DATABASE spring_ai_rag_agent_manage_e2e`；Milvus 侧为独立 collection `kb_chunks_e2e`。

## 约束

- 不修改业务代码；唯一共享配置改动是 `vite.config.ts` 的 `API_PROXY_TARGET`（默认仍是 8088）。
- `npm run build`（vue-tsc + vite）必须保持 0 错误（`tsconfig.app.json` 只含 `src/**`，E2E 文件不参与构建）。