# P1.2-S42 复验：流式拒答收尾（独立复核 + 浏览器级实测）

> 验收快照：HEAD `5240cb4794cc7112bb66df9eefd364360e3f9a4b`（父 `e8f2c53`）
> jar `spring-ai-rag-agent-manage-admin-0.0.1-SNAPSHOT.jar` = `747B703429DFA59B5218F23A4FCB648D7D0BB37A2ED7B404109F75BCFD9146AB`
> 155,709,163 B，mtime `2026-12-21 00:47:31`（源码 mtime `00:46:24`，早于 jar；已解包核对 `BOOT-INF/classes/.../ChatService.class` 含 `flushRest`/`incompleteTokenPrefixIndex`/`emitNormalSuffix` 各 1 次）
> worktree `D:\ai-project\wt-s42e2e`（detached）；验证者：测试工程师。**全程只验不改码，未 commit/push。**

**结论：PASS。P0 = 0，P1 = 0。** 5 项场景 4 PASS + 1 N/A（无可用语料触发，已说明理由）。
唯一“异常现象”是我方环境陷阱（见 §5），**不是产品缺陷**。

---

## 1. 代码级复核（`git diff e8f2c53 5240cb4`：2 文件 +99/-13）

`ChatService.java` +46/-13、`ChatStreamServiceTest.java` +53/-0 —— 与任务书“99 行”一致，未扩散。

| 复核点 | 结论 | 依据 |
|---|---|---|
| 普通正文零延迟 | PASS | `incompleteTokenPrefixIndex` 只在“尾部可能是 token 前缀”时返回 `<` 位置，否则返回 `text.length()` → 整段立即下发 |
| 半截 token 不泄漏 | PASS | 判定用 `TOKEN.startsWith(tail) && tail.length()<TOKEN.length()`（L477-489）；从 `max(from, len-TOKEN.len()+1)` **正序**扫描，规避老实现 `lastIndexOf('<')` 在 `<<` 收全时提前放行 |
| 流结束/取消不丢字 | PASS | 两处调用点均改 `flushRest`（L225 取消、L307 正常结束）；`flushRest` 只截掉末尾半截 token 前缀，其余**无条件** `sink.send` |
| 非 normal 分支未动 | PASS | diff 只触及 `normal` 分支与三处 helper；`undecided`/`refusal` 逻辑与 `RecallResult` 未变 |
| 既有 3 条断言未放宽 | PASS | `git show e8f2c53:...ChatStreamServiceTest.java` 对比：原 5 条流式用例逐字未改，仅**新增** 2 条 |

## 2. 两条新测试的“真实性”验证（变异测试）

把 `ChatService.java` 整体替换为 `e8f2c53` 版本（无 BOM UTF-8 写入；`difflib` 逐行比对 e8f2c53 原文 diff=0 行），
跑 `ChatStreamServiceTest` → **`Tests run: 11, Failures: 3`**（日志 `%TEMP%\s42_mutant.log`）：

```
[ERROR] ChatStreamServiceTest.streamTokenSplitPerCharacterNeverLeaks:350
Expecting actual: "正常回答：<<KB_NO_ANSWER_7f3c9a2e>>" to contain: "知识库中未找到相关内容。"
[ERROR] ChatStreamServiceTest.streamTextContainingLoneLessThanIsFullyDelivered:373
expected: "比较时 a < b 成立"   actual: "比较时 a "
```

→ 新测试**真能抓到老实现的两个缺陷**（token 泄漏、孤立 `<` 吞正文），不是“必过断言”。

**额外发现（信息性）**：3 条 RED 里的 `streamTokenSplitAcrossDeltasNeverLeaks` 是 `e8f2c53` **自带**的既有用例（本次 diff 未改它），说明 `e8f2c53` 自身的测试基线就是红的（该提交大概率没跑全量用例），`5240cb4` 一并修好。不影响本次判定，但「上一个提交 green」不能直接采信。

还原为 `5240cb4` 版本后 `git status` 干净（源码 SHA256 `087432F3…CDF65E6` 与还原前一致）。

## 3. 全量测试

```
mvn -o -pl spring-ai-rag-agent-manage-admin -am test -DargLine='-Xms128m -Xmx640m -XX:MaxMetaspaceSize=320m'
→ Tests run: 304, Failures: 0, Errors: 0, Skipped: 0   BUILD SUCCESS
```
（日志 `%TEMP%\s42_final_test.log`；本次 diff 新增 2 条用例，304 已含这 2 条）

## 4. 浏览器级实测（Playwright 真 Chrome `channel:'chrome'`，`retries=0`，后端 8091 / 前端 8011）

| # | 场景 | 结论 | 证据（`%TEMP%\s42-evidence\`） |
|---|---|---|---|
| 1 | 长答案逐段出现 | **PASS** | `run1.json`：15 个 delta 帧，长度 `17→82→118→185→…→721` 单调递增，`firstMs=427 lastMs=1815`；控制台 0 error；`scene1-long.png` 肉眼可见分段 |
| 2 | 短答案 `珀金哪年出生` | **PASS** | 气泡 `珀金于1838年出生 [1]。`，`has1838=true`，`assistantBubbles=1`（非空、非重复）；`scene2-short.png` |
| 3 | 中途停止 | **PASS** | 2.6s 时停止按钮可见并点中；已出内容保留（`midLen=301 → afterLen=320`）；提示「已停止生成」；后端 `qa_usage` 最新行 `partial=1, latency_ms=2681`（`stop-evidence.json`、`scene3-stop.png`、`p1-stop.png`） |
| 4 | 拒答（N12 + N20） | **PASS** | 两条均**逐字** `知识库中未找到相关内容。`（`isStandardPhrase=true`，判定为 `txt === 标准话术` 全等）；`/KB_NO\|7f3c9a2e\|<<\|>>/ = false`；`bubbles=1` 非空气泡；`scene4-N12.png`、`scene4-N20.png` |
| 5 | 含 `<` 的正文 | **N/A** | `_s31` 副本库 645 段中 `content LIKE '%<%'` = **0**（563 段完全无尖括号），无法构造合法提问，不硬凑。该路径由 `streamTextContainingLoneLessThanIsFullyDelivered` + §2 的 RED 结果覆盖 |

真机日志（`%TEMP%\s42_back2.out`）佐证：
`流式问答完成 … 答案长度=721 生成层拒答=false` / `答案长度=12 生成层拒答=true` / `拒答分支：无分段过阈值，不调用模型`。

## 5. 环境陷阱（**不是缺陷**，但必须记录）

中途为省事用 `CREATE TABLE … LIKE` 克隆 `_s31`，**丢掉了 `fk_ai_session_event_session` / `fk_ai_session_index_session` 的 `ON DELETE CASCADE`**，
导致「新建对话」看似失效（POST 返回 0 条、GET 又回来 1792 条），并造成“停止后追问答上一轮内容”的错觉。
用 `SHOW CREATE TABLE` 的完整 DDL 重建副本库（FK 恢复）后复测：新建对话清空正常、停止后追问正常返回标准拒答。
**原始 `e2e` 库与 `_s31` 库均有正确 FK，不受影响；产品代码无需改动。**

## 6. 环境与数据纪律

- 后端 8091：`SPRING_PROFILES_ACTIVE=e2e`，`--spring.datasource.url=…_s42`、`--spring.flyway.enabled=false`、`--spring.data.redis.database=14`、
  `--spring.ai.vectorstore.milvus.collection-name=kb_chunks_s31`、`--app.retrieval.collection-name=kb_chunks_v2_s31`、`mode=vector`、`rerank.enabled=false`。
- 前端 8011：`npm run dev -- --port 8011 --strictPort`，`API_PROXY_TARGET=http://localhost:8091`。
- **8088 / 5173 / 8010 全程未监听**（收尾 `Get-NetTCPConnection` 已确认）。
- 线上库前后快照一致：**`flyway MAX=7` / 12 表 / `document_chunk=645` / 无 `qa_trace`、`eval_*`、`qa_feedback`**（零 DDL、零 INSERT）。
- Milvus `kb_chunks_s31` = 645、`kb_chunks_v2_s31` = 645，只读消费未写入。

## 7. P2（记录，不升级）

1. **停止后本轮不落 ASSISTANT 事件**：`ai_session_event` 该轮只有 USER（seq 未配 ASSISTANT），刷新后已出内容不恢复（同会话内 UI 保留）。既有流式行为，非本次 diff 引入。
2. **停止时 `qa_usage` token 为 0**：`partial=1, prompt_tokens=0, completion_tokens=0`（latency 997ms），成本/用量被低估。
3. **停止时不下发 `done`**：无 `messageKey`/`usage` 收尾帧，前端只能靠本地「已停止生成」提示。
4. **断开时的服务端日志噪音**：客户端断开后 `GlobalExceptionHandler` 打印 `AsyncRequestNotUsableException` + `No converter for Result with preset Content-Type 'text/event-stream'`（`%TEMP%\s42_back2.out` 01:00:33）。不影响前端与数据，但会污染错误日志/告警；建议对 SSE 断连单独 `@ExceptionHandler` 降为 DEBUG。

## 8. 未覆盖项

- 场景 5（含 `<` 正文）真机不可触发，仅单测覆盖。
- 未覆盖多客户端并发流式、移动端窄屏渲染、SSE 代理超时链路（不在本单范围）。

## 9. 收尾清理（证据）

- 进程：java 8091（pid 26888）、vite 8011（pid 19028 + cmd 4768）已 Stop-Process；收尾 `Get-NetTCPConnection 8088,5173,8010,8091,8011 -State Listen` 返回空（全部未监听）。
- 数据库：副本库 `spring_ai_rag_agent_manage_s42` 已 DROP（`19 → 16` 个 `spring_ai_rag_agent_manage*` 库中不含 s42）；线上库复查仍 `flyway=7 / 12 表 / 645 片段 / forbidden=[]`。
- 文件：worktree 内 10 个调试脚本（`s42-dbg*.mjs` / `s42-run*.mjs`）已删除；`git status` 仅剩本报告 1 个未跟踪文件（不 commit）。
- 保留素材（供复看，不随仓库提交）：`%TEMP%\s42-evidence\`（截图 + run1/run2/stop JSON）、`s42_final_test.log`、`s42_mutant.log`、`s42_back2.out`。