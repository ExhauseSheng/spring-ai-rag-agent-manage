# spring-ai-rag-agent-manage

基于 Spring Boot 4 + Spring AI 2 的企业知识库管理后台（Maven 多模块 parent 结构）。

**当前进度：M1–M5 已实现；P1.1 检索增强与 P1.2 OCR/表格 Tool 已实现，增强能力默认关闭** — 账号权限、知识库 CRUD/授权、文档上传与解析、四种分段策略、向量化与召回测试、多轮问答（引用/拒答/压缩）、SSE 流式、hybrid/rerank/query rewrite、OCR 四模式、表格结构化 + 9 只读工具 + 两阶段 Tool Agent、首页概览、403 与加载态收尾。

## 技术栈

- Java 21
- Spring Boot 4.2.0（Spring Security 7、Flyway、MyBatis-Plus 3.5.19 + `mybatis-plus-jsqlparser`）
- Spring AI 2.1.0（Ollama / DeepSeek 双对话模型、Milvus 向量库、Session JDBC）
- MySQL 8 + Redis（验证码、限流、JWT 注销黑名单）
- MinIO（生产对象存储）或本地磁盘（`app.storage.type=local`）
- 前端：Vue 3 + Vite + TypeScript + Element Plus
- E2E：Playwright（真实浏览器，独立 8089/5273 环境）

## 模块

| 模块 | 说明 |
|------|------|
| `spring-ai-rag-agent-manage` | 父工程，统一管理依赖与版本 |
| `spring-ai-rag-agent-manage-admin` | 后端（认证/用户/知识库/文档/分段/召回/问答/审计） |
| `spring-ai-rag-agent-manage-ui` | 管理后台前端 + Playwright E2E |

## 目录速览

后端关键包（`spring-ai-rag-agent-manage-admin/src/main/java/.../admin/`）：

| 包 | 职责 |
|----|------|
| `auth` | 登录、JWT、图形验证码、登录限流、令牌版本（token epoch） |
| `user` | 用户管理（仅 ADMIN） |
| `knowledge` | 知识库 CRUD/授权、可见范围策略（KbVisibilityPolicy）、批量删除、问答配置 |
| `document` | 文档上传、解析状态机、重新解析、下载 |
| `chunk` | 分段增删改/排序、向量同步 |
| `recall` | 召回测试 |
| `chat` | 多轮问答、会话持久化、上下文压缩 |
| `audit` | 关键操作审计日志（当前为知识库批量删除） |
| `dashboard` | 首页概览统计（4 计数 + 最近上传 + 失败文档） |
| `storage` | 对象存储抽象（MinIO / 本地磁盘） |
| `common`、`config` | 统一 Result/异常、Security、Jackson、MyBatis-Plus |

前端（`spring-ai-rag-agent-manage-ui/src`）：`api`（接口封装）、`views`（页面）、`stores`（Pinia）、
`router`（路由/403 守卫）、`layout`、`composables`（`useRequest`）、`e2e`（Playwright 基建与用例）。

## 前置条件

必需（版本为本机实测可运行版本；未验证更低版本）：

- **MySQL** 8.0（实测 8.0.46；更低版本未验证）`localhost:3306`，本地默认 `root/root`；库名 `spring_ai_rag_agent_manage`，首次启动自动创建
- **Redis**（实测 8.10.3）`localhost:6379`，本地默认密码 `root`；local 用默认 DB 0，E2E 用 DB 2
- **Milvus**（实测 `milvusdb/milvus:v3.0.6`）`localhost:19530`；**无需手工建集合**：`initialize-schema=true` 启动时自动创建 `kb_chunks`（E2E 为 `kb_chunks_e2e`，1024 维）

按使用场景：

- **Ollama** `localhost:11434`：向量化始终需要 `qwen3-embedding:0.6b`；`LLM_PROVIDER=ollama` 时对话还需 `qwen3:8b`
- **DeepSeek**：默认对话方（`LLM_PROVIDER=deepseek`）需 `DEEPSEEK_API_KEY`（环境变量或 `application-local.yml`）
- **MinIO** `localhost:9000`：仅 `app.storage.type=minio` 时需要；本地 profile 默认磁盘存储

## 启动

### 1. 本地开发（后端 8088 + 前端 5173）

```bash
# 1) 本地配置（含数据库/Redis 凭据；application-local.yml 已被 gitignore）
cd spring-ai-rag-agent-manage-admin
cp src/main/resources/application-local.yml.example src/main/resources/application-local.yml

# 2) 后端：端口 8088；默认 profile 即 local，首次启动 Flyway 自动建表
#
#    ⚠️ 启动护栏（LiveDbGuardEnvironmentPostProcessor）：示例配置的库名与线上库同名
#    （spring_ai_rag_agent_manage），未显式放行时启动会在任何 DataSource/Flyway 之前
#    直接失败——这是为了**防止误连线上库并被自动迁移**，不是故障。二选一：
#
#    ① 推荐：把 datasource 指到独立开发库（命令行参数优先级高于 application-local.yml），无需放行
mvn spring-boot:run -Dspring-boot.run.profiles=local \
  -Dspring-boot.run.arguments="--spring.datasource.url=jdbc:mysql://localhost:3306/spring_ai_rag_agent_manage_dev?createDatabaseIfNotExist=true&useUnicode=true&characterEncoding=utf8&serverTimezone=Asia/Shanghai"
#
#    ② 仅当你确认该名字的库是本机受控副本、不是线上实例时，才显式放行本次进程：
ALLOW_LIVE_DB=true mvn spring-boot:run -Dspring-boot.run.profiles=local
#
#    Windows 写法：Git Bash 用上面的 `ALLOW_LIVE_DB=true mvn ...`；
#    PowerShell 用 `$env:ALLOW_LIVE_DB='true'; mvn ...`。
#    生产/受控演练确实需要连线上库时，才显式设 ALLOW_LIVE_DB=true（环境变量或 -D 均可）。

# 3) 前端（另开终端）：端口 5173，/api 默认代理到 http://localhost:8088
cd ../spring-ai-rag-agent-manage-ui
npm install        # 首次
npm run dev
```

浏览器打开 `http://localhost:5173`。

### 2. E2E 隔离环境（后端 8089 + 前端 5273）

E2E **不占用**本地 8088/5173：独立端口、独立库 `spring_ai_rag_agent_manage_e2e`、Redis DB 2、
Milvus collection `kb_chunks_e2e`、存储目录 `admin/target/e2e-storage`，并关闭 captcha/限流。

```bash
cd spring-ai-rag-agent-manage-ui
npm install
npm run test:e2e          # Playwright webServer 自动拉起 8089 + 5273，并执行种子 + 用例
```

默认使用系统 Chrome（`channel=chrome`）；用 Edge：`PW_CHANNEL=msedge npm run test:e2e`。
如需 Playwright 自带 Chromium：`npm run test:e2e:install`。

手工起停（调试用）：

```bash
# 终端 1：e2e 后端（8089）
cd spring-ai-rag-agent-manage-admin
mvn spring-boot:run -Dspring-boot.run.profiles=e2e

# 终端 2：e2e 前端（5273）
cd spring-ai-rag-agent-manage-ui
API_PROXY_TARGET=http://localhost:8089 npm run dev -- --port 5273 --strictPort

# 种子 / 清理
npm run e2e:seed
npm run e2e:clean
```

## 账号

| 账号 | 密码 | 说明 |
|------|------|------|
| `admin` | `admin123` | 内置管理员。首次启动由 `AdminBootstrapRunner` 按 `app.auth.default-password` 创建；local/e2e 默认均为 `admin123` |
| `e2e_user` | `pass1234` | **仅 E2E 种子**创建的普通用户（role=USER）；本地环境没有内置普通用户 |

本地普通用户：由管理员登录后在「用户管理」新建（创建时设置密码，最少 6 位），或在库授权弹窗中授权既有用户。

## 端口清单

| 服务 | 端口 | 说明 |
|------|------|------|
| 后端（local） | **8088** | `application.yml` 默认端口 |
| 前端（local） | **5173** | Vite dev，`/api` 代理 8088 |
| 后端（E2E） | **8089** | `application-e2e.yml`，独立库/存储 |
| 前端（E2E） | **5273** | `API_PROXY_TARGET=http://localhost:8089` |
| MySQL | **3306** | local / test / e2e 三个库 |
| Redis | **6379** | E2E 使用 DB 2 |
| Milvus | **19530** | E2E collection `kb_chunks_e2e` |
| Ollama | **11434** | `qwen3-embedding:0.6b`（始终）；`qwen3:8b`（ollama 对话） |
| MinIO | **9000** | 可选；`storage.type=minio` 时使用 |

## 检索增强（P1.1，experimental，默认关闭）

以下能力**均不默认启用**（S5 benchmark 未达 P1 验收线 Recall@5 0.74，如实保留负结果）：

| 能力 | 配置 | 实测 | 开启方式 |
|---|---|---|---|
| 混合检索（dense + BM25，等权 RRF） | `app.retrieval.mode: hybrid` | Recall@5 0.72 vs vector 0.64；table 0.25→1.00；P95 96.7ms | 先 `POST /api/admin/search/rebuild` 建 `kb_chunks_v2`，再改 mode |
| Rerank（bge-reranker-base CPU） | `app.retrieval.rerank.enabled: true` | 160 字截断 0.52（负收益）；放开截断 0.68–0.72 但 P50 1.4–1.6s | 起 `tools/rerank/serve_rerank.py`（8010，模型走 ModelScope） |
| Query 改写（qwen2.5:1.5b） | `app.retrieval.query-rewrite.enabled: true` | 暖态增量 10–15ms；编号/短查询规则短路；失败回退原 query | `ollama pull qwen2.5:1.5b` |

> 加权 RRF 的 `dense-weight` 默认 **1.0**（等权）：sweep 实测 w=2:1 会让 table recall 掉回 0.25，权重不是好旋钮。

## OCR 模式（批 3-C）

| 配置 | 说明 |
|---|---|
| `app.ocr.mode=vision`（默认） | OpenAI 兼容视觉大模型（`POST {base-url}/chat/completions`）。必配 `app.ocr.vision.base-url/model/api-key`，缺任一即启动失败（错误消息点名具体键）；启动不探活、不发云端请求 |
| `app.ocr.mode=remote` | 企业内网 OCR：必配 `APP_OCR_ENDPOINT`；启动时 `GET {endpoint}/health` 探活（3s）。缺失或不可达且 `health-required=true` → **启动失败** |
| `app.ocr.mode=fake` | Java 内置确定性 fake：零 GPU/零联网/零端口/零费用，只用于本地调试与断网测试 |
| `app.ocr.mode=off` | 运维关停：启动不探活，扫描件上传按既有文案 400「OCR 未启用」 |

```bash
# 本地调试（fake）
mvn spring-boot:run -Dspring-boot.run.arguments=--app.ocr.mode=fake
# 故障注入：第 3 页失败（验证页级重试/断点续跑）
mvn spring-boot:run -Dspring-boot.run.arguments="--app.ocr.mode=fake --app.ocr.fake.fail-pages=3"
```

vision 关键配置（环境变量）：`APP_OCR_VISION_BASE_URL` / `APP_OCR_VISION_MODEL` /
`APP_OCR_VISION_API_KEY` / `APP_OCR_VISION_DPI`（默认 200，上限 300）/
`APP_OCR_VISION_TIMEOUT_MS` / `APP_OCR_VISION_TEMPERATURE` / `APP_OCR_VISION_MAX_TOKENS`。
`app.ocr.vision.extra-body` 原样透传厂商私有字段；默认为 DeepSeek 关思考（`thinking:{type:disabled}`，省钱红线）。
页级保真复核（`app.ocr.vision.fidelity.*`）默认“标记不阻断”：可疑页原因追加进
`document.ocr_fail_reason` 的 `fidelity-review: p3:CODE; p5:CODE`，不改变 `ocr_status` 语义。

remote 线路（内部契约）：`POST {endpoint}/ocr`，JSON `{page_no,image_base64,content_type?,lang?}` →
`{page_no?,markdown}`；`app.ocr.api-key` 非空时带 `Authorization: Bearer <key>`（不落日志）。
`remote` 启动探活不可达且 `health-required=false` 时只 WARN 继续（首次识别会失败）。

## 已知限制

- **OCR 依赖企业内网服务**：`mode=remote` 必须能访问 `APP_OCR_ENDPOINT`；无外网/内网服务时本地只能用 fake（不产生真实识别结果）。
- **流式输出已支持**：`/api/knowledge-bases/{kbId}/chat/stream` 为 SSE（`meta → delta* → done`）；非流式 `/chat` 仍保留。
- **单进行中会话**：每个「用户 × 知识库」只有一个进行中会话；「新建对话」会清空该会话历史与压缩摘要。
- **失败文档弹窗上限**：首页概览的失败文档弹窗最多展示最近 100 条；失败总数 > 100 时标题显示「共 N 条，展示最近 100 条」。

## 数据库迁移（Flyway）

启动时自动执行（local/test/e2e 均开启 `spring.flyway.enabled: true`）：

| 版本 | 文件 | 内容 |
|------|------|------|
| V1 | `V1__init_m1.sql` | `sys_user` / `knowledge_base` / `kb_authorization` |
| V2 | `V2__init_m2.sql` | `document` / `document_chunk` + 库默认分段策略 |
| V3 | `V3__m3_vector_state.sql` | 分段向量化状态 `embedded` |
| V4 | `V4__m3_qa_config.sql` | 问答配置 `kb_qa_config` |
| V5 | `V5__m4_token_epoch.sql` | 令牌版本 `token_epoch`（权限失效即时生效） |
| V6 | `V6__audit_log.sql` | 关键操作审计 `audit_log` |

> 完整迁移清单见 `db/migration/`，当前至 **V17**：V7 `qa_usage`、V8 `qa_trace_and_eval`、V9 `qa_trace_hits_json_and_time_index`、V10–V12 `qa_feedback*`、V13 `kb_retrieval_policy`、V14 `ocr_document_fields`、V15 `kb_qa_config_query_rewrite`、V16 `document_ocr_page`、V17 `table_data_model`（表格结构化：`document_table*` / `column_synonym` / `qa_tool_state`）。

合并分支后若出现 checksum mismatch（本地 `flyway_schema_history` 与迁移文件不一致）：

1. **优先**用 Flyway CLI `repair` 对齐历史（需本机安装 Flyway CLI 及 MySQL 驱动；在仓库根目录执行）：
   ```bash
   flyway -url=jdbc:mysql://localhost:3306/spring_ai_rag_agent_manage \
     -user=root -password=root \
     -locations=filesystem:spring-ai-rag-agent-manage-admin/src/main/resources/db/migration \
     repair
   ```
2. 本地开发库数据可丢弃时，直接重建干净库（`createDatabaseIfNotExist=true` 会重新建库并跑 V1–V17）：
   `DROP DATABASE spring_ai_rag_agent_manage;` 后重启后端。
3. **不要删除或改写已应用的迁移文件**；测试库/E2E 库同理。

### 全新部署：`ai_session*` 三表不在 Flyway 内（必须额外执行一次）

`ai_session` / `ai_session_index` / `ai_session_event` 由 Spring AI Session JDBC starter 所有，
**不在 Flyway 迁移里**。生产默认 `spring.ai.session.repository.jdbc.initialize-schema=never`
（应用启动不做 DDL），所以全新部署必须额外执行一次建表脚本（脚本幂等，重复执行不报错）：

```bash
mysql -h <host> -u <user> -p <database> < docs/deploy/session-table.sql
```

执行后核对 `SHOW TABLES LIKE 'ai_session%'` 返回 3 行。local / e2e / test profile 已把
`initialize-schema` 覆盖为 `always`，新库可由应用启动自建，无需手工执行。

## 测试与构建

```bash
# 后端：当前全量 972 例（Milvus/MySQL/Redis 起；以最近一次全量日志为准）
mvn test          # 依赖已缓存时可加 -o 离线运行

# 前端类型检查 + 构建
cd spring-ai-rag-agent-manage-ui && npm run build

# E2E：AC1–AC6 + smoke，自动拉起 8089/5273 并重建种子
npm run test:e2e
```

## 核心接口（节选）

| 模块 | 代表接口 |
|------|----------|
| 认证 | `POST /api/auth/login`、`GET /api/auth/captcha`、`POST /api/auth/logout`、`GET /api/auth/me` |
| 用户 | `GET/POST /api/users`、`PUT/DELETE /api/users/{id}`（仅 ADMIN） |
| 知识库 | `GET /api/knowledge-bases`（全量，Chat 下拉用）、`GET /page`、`POST /batch-delete`、`POST/PUT/DELETE /{id}`、`/authorizations` |
| 文档 | `GET/POST /api/knowledge-bases/{kbId}/documents`、`GET/PUT/DELETE /api/documents/{docId}`、`/reparse`、`/download` |
| 分段 | `GET/POST /api/documents/{docId}/chunks`、`PUT/DELETE /api/chunks/{chunkId}` |
| 召回 / 问答 | `POST /api/knowledge-bases/{kbId}/recall-test`、`GET/PUT /api/knowledge-bases/{kbId}/qa-config`、`POST .../chat`、`GET/POST .../chat-session` |
| 首页 | `GET /api/dashboard/overview` |

统一响应体：`{"code":0,"message":"success","data":...}`；401/403/400/409 同结构。

## 文档

- `docs/功能调研报告-企业级知识库系统.md` — 行业功能全景
- `docs/功能设计文档-P0.md` — P0 功能设计（五项决策已拍板）
- `docs/排期计划-P0.md` — M1–M5 任务与验收标准
- `docs/技术实现报告-后端P0.md` — 后端选型与架构
- `docs/M2测试报告.md`、`docs/M3测试报告.md`、`docs/M4测试报告.md` — 阶段测试与缺陷记录

## 后续路线

多会话/会话管理 → 企业权限线（组织架构 → 文档级 ACL → SSO → 权限一致性 → 审计）→ 开放 API/连接器。