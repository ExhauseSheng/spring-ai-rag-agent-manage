# spring-ai-rag-agent-manage

基于 Spring Boot 4 + Spring AI 2 的知识库管理后台（Maven 多模块 parent 结构）。

**当前进度：M1 完成** — 账号权限、用户管理、知识库 CRUD、库级授权，前后端已联调。

## 技术栈

- Java 21
- Spring Boot 4.2.0（Spring Security 7、Flyway、MyBatis-Plus 3.5.19）
- Spring AI 2.1.0
- MySQL + Redis（JWT 注销黑名单）
- 对话/摘要大模型：**Ollama + DeepSeek 双模型共存**，环境变量 `LLM_PROVIDER` 切换（**默认 `deepseek`**，云端 `deepseek-chat` 需 `DEEPSEEK_API_KEY`；设 `LLM_PROVIDER=ollama` 用本地 `qwen3:8b`）
- 向量模型：Ollama（`qwen3-embedding:0.6b`，始终使用，不受 `LLM_PROVIDER` 影响）
- 前端：Vue 3 + Vite + TypeScript + Element Plus

## 模块

| 模块 | 说明 |
|------|------|
| `spring-ai-rag-agent-manage` | 父工程，统一管理依赖与版本 |
| `spring-ai-rag-agent-manage-admin` | 后端（认证/用户/知识库/授权） |
| `spring-ai-rag-agent-manage-ui` | 管理后台前端 |

## 前置条件

- MySQL `localhost:3306`（账号 `root/root`，首次启动自动建库 `spring_ai_rag_agent_manage`）
- Redis `localhost:6379`（密码 `root`）
- Ollama `localhost:11434`（M1 未强依赖；RAG 阶段向量检索**始终**需要 `qwen3-embedding:0.6b`；`LLM_PROVIDER=ollama` 时对话还需 `qwen3:8b`）
- DeepSeek API Key（**默认对话方**需要，配置到 `application-local.yml` 或环境变量 `DEEPSEEK_API_KEY`；仅用 `LLM_PROVIDER=ollama` 时可不配）

## 启动

```bash
# 1. 本地配置（含数据库/Redis 凭据，已被 gitignore）
cd spring-ai-rag-agent-manage-admin
cp src/main/resources/application-local.yml.example src/main/resources/application-local.yml

# 2. 后端（端口 8088）
mvn spring-boot:run -pl spring-ai-rag-agent-manage-admin -Dspring-boot.run.profiles=local

# 3. 前端（端口 5173，/api 代理到 8088）
cd ../spring-ai-rag-agent-manage-ui
npm install   # 首次
npm run dev
```

浏览器打开 `http://localhost:5173`，账号 **admin / admin123**（首次启动自动创建）。

## 接口（M1）

| 方法 | 路径 | 说明 |
|------|------|------|
| POST | `/api/auth/login` | 登录，返回 token + 用户信息 |
| POST | `/api/auth/logout` | 登出（token 进 Redis 黑名单即刻失效） |
| GET | `/api/auth/me` | 当前用户 |
| GET/POST | `/api/users` | 用户列表 / 新建（仅 ADMIN） |
| PUT | `/api/users/{id}` | 编辑（仅 ADMIN） |
| PUT | `/api/users/{id}/reset-password` | 重置密码（仅 ADMIN） |
| PUT | `/api/users/{id}/status` | 停用/启用（停用即踢线，仅 ADMIN） |
| DELETE | `/api/users/{id}` | 删除（级联清授权，仅 ADMIN） |
| GET/POST | `/api/knowledge-bases` | 知识库列表（按权限过滤）/ 新建 |
| PUT/DELETE | `/api/knowledge-bases/{id}` | 编辑 / 删除（仅 ADMIN） |
| GET/PUT | `/api/knowledge-bases/{kbId}/authorizations` | 库级授权读写（仅 ADMIN） |

统一响应体：`{"code":0,"message":"success","data":...}`；401/403/400/409 同结构。

## 测试

```bash
mvn -pl spring-ai-rag-agent-manage-admin test    # 32 个测试（集成测试用 spring_ai_rag_agent_manage_test 库）
cd spring-ai-rag-agent-manage-ui && npm run build  # vue-tsc 类型检查 + 构建
```

## 文档

- `docs/功能调研报告-企业级知识库系统.md` — 行业功能全景
- `docs/功能设计文档-P0.md` — P0 功能设计（v0.2，五项决策已拍板）
- `docs/排期计划-P0.md` — M1–M5 任务与验收标准
- `docs/技术实现报告-后端P0.md` — 后端选型（v1.1，含 Sessions/MinIO/LLM 可替换性）
- `docs/superpowers/plans/2026-12-04-m1-auth-kb.md` — M1 实施计划

## 后续路线（见排期计划）

M2 文档上传与分段 → M3 向量化与召回 → M4 多轮问答 → M5 整体验收
