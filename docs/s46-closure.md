# P1.2 收口报告（S44 工程债 + S46 回归）

> 2026-12-23 ｜ 分支 `feature/p1.2` ｜ HEAD `5cf6361`（S44 第 1 批已提交并推送 feature/p1.2）
> 本文件随每批更新，数字一律写绝对数并标树（v2/v4）；v2 评测与浏览器 E2E 由独立测试在后续批次补跑。

## 1. 工程债处置（S44）

| # | 债 | 处置 |
|---|---|---|
| 1 | 取消流 token=0 | 不改。partial 无 usage 时按已产出文本 chars/1.5 估 completion；prompt 仍 0 是已知低估 |
| 2 | 取消不落 ASSISTANT | 已改 `ChatService.cancelHandler`：落“原文+（已停止）”，CAS 保证一次 |
| 3 | 取消无 done 帧 | 不改。①`SseChatStreamSink.send` 在 `finished||cancelled` 直接 return（`cancelIfUnfinished()` 先置 `cancelled=true` 再回调），落帧是 no-op；②客户端 Abort 后连接已断，无接收方；③前端「停止生成」用 AbortController，已有断言 abort 后 console error 为空；④刷新能恢复靠第 2 条「（已停止）」半条消息。不做假 done |
| 4 | SSE 断连日志噪音 | S43 已修（DEBUG，不 ERROR） |
| 5 | 同一 kb 两次 select | 已改 `QaConfigService.effective(kbId)` 单次查询返回 row；`RecallService` 用 `RetrievalPolicyResolver.resolve(KbQaConfig row)`。`resolve(Long)` 已整段删除（主仓 grep 0 命中），测试改为 `resolve(row)` / `resolve((KbQaConfig) null)` |
| 6 | <21 字不流式 | 不改。`flushRest` 保证不丢字；属前端渲染批处理，已知取舍 |
| 7 | docs 过期口径 | 本文件统一校：char-budget 自 S37 废弃；s41-baseline 559/679 已降级为单次样本说明 |
| 8 | recall-test 三字段 | 已加 `rerankedCount/rerankApplied/retrievalMode`（+`modeDegraded`）。`retrievalMode` 与 trace 同一表达式：实际 `HYBRID`/`VECTOR`，early-return 也按实际 `usedHybrid` |
| 9 | fresh 库 15 表 | **写部署文档，不补 V15**。`ai_session*` 归 Spring AI starter 所有；补 V15 会双主 |
| 10 | 升级顺序 | **先 Flyway 到 V14，再换 jar**；V14 全可空、旧 jar 可读已实证；反向不支持 |
| 11 | min-free 3400 依据 | 已在 `GpuProperties` 注释：3108 + 9.4%；整卡 vs 增量 1278 已写 |
| 12 | sidecar-endpoint | 不存在该键；唯一键 `app.retrieval.rerank.endpoint`（`application.yml`） |
| 13 | 2 列表格缺口 | v1 只处理 ≥3 列表格；2 列返回 `table=false` 按普通文本切分（已知取舍） |
| 14 | preemptCount | 进程内存态、重启清零；不加表不加列 |
| 15 | S43 P2 | P2-1 接受不改；P2-2 部署要求见 §3；P2-3 已补 MockMvc 断连断言 |
| 16 | Python stamp | 收口证据附 `serve_ocr.py`/V14/jar 字节 SHA256 与源码 mtime（见最终回执） |
| 17 | 自家 OCR 孤儿 | PID 文件 v2 格式 `2<TAB>pid<TAB>startEpochMillis<TAB>port<TAB>scriptPath`，路径 `target/.ocr/serve_ocr-<port>.pid`（target 已 gitignore）；旧 1 行格式 `read` 返回空 = 不可信。**写入**：launcher 启动后立即写（`OcrSidecarLauncher` 启动处），`startEpochMillis` 取进程真实 `startInstant()`；读不到则不写文件并 WARN（此时孤儿只能人工清）。**删除**：正常停止会删——`stopAndAwaitFree()` 与 `@PreDestroy shutdown() → stopProcess()` 各删一次；回收成功后 `OcrStartupValidator` 也会删（`OcrPidFile.delete(port)`）。**残留**：崩溃 / 被杀 / 断电等异常退出时文件会留下 → 下次启动按四条件认领；不认领时一律不删该文件（只 WARN + 抛 `PORT_OCCUPIED`）。**回收判据四条件全满足**：①v2 可解析且 `port` == 当前端口；②pid 存活且 `startInstant()` 与 `startEpochMillis` 差 ≤2s；③`scriptPath` 绝对归一后相等（记录为空 → 不认领）；④`GET /health` 返回 200 且 JSON 同时含 `status/device/cuda_available/model_loaded` 四键（只验键不验值，模型加载中也可回收；超时 2.5s，最多 2 次）。**不看命令行**：Windows JVM 对非 Java 进程 `commandLine()` 恒空（连自己 spawn 的也读不到，见 `OcrPidFile` javadoc），所以判据只用 pid/startInstant/port/scriptPath/health。回收动作：杀前先快照 `descendants()` → `destroy()` → 500ms → `destroyForcibly()` → 对快照逐个强杀子孙 → 等端口 ≤5s，仍占抛 `PORT_OCCUPIED（回收失败）`。任一条件不满足：不 kill、不删 PID 文件，WARN 带 pid/文件路径/端口/`taskkill /PID <pid> /F`，抛 `PORT_OCCUPIED` 拒绝启动。人工清理：删 PID 文件或按日志 `taskkill /PID <pid> /F` |
| 18 | 重启只接管近 5min PENDING | **设计取舍（防误捞）**：把真该失败的久等任务捞回来会掩盖问题。重启时超过 `pending-timeout-ms` 的 PENDING 不接管 → 最终由 30min 清扫判「OCR 排队超时（30 分钟未开始）」→ 用户应重新上传，或等空闲后点「OCR 重识别」重试 |
| 19 | VramWaitTracker/plans 内存态 | 已知限制，重启清零；不加表 |
| 20 | updated_at=NOW() | 保留防御性写法；当前 DDL `on update CURRENT_TIMESTAMP` 下该变异物理不可观测，已在 `OcrStateWriter` 注释写明 |

## 2. S46 回归（本批已跑）
- 后端：`mvn -o -pl spring-ai-rag-agent-manage-admin -am clean test` = **441 / 0 / 0 / 0**（起点 426；中间态 439 是 v3 树，不引用、不背书）。
- 前端：`npm run build` EXIT 0（仅既有 chunk 体积 warning）。
- v2 评测 / 浏览器 E2E：待独立测试按最终 code 态补跑；本报告不写自证结论。

## 3. 部署须知（生产）
1. **升级顺序**：先执行 Flyway（V14 新增 6 个可空列 + 普通索引），再替换 jar；不要先换 jar。
2. **session 三表**：`ai_session` / `ai_session_event` / `ai_session_index` 由 Spring AI starter 创建，不在 Flyway。
   生产 `spring.ai.session.repository.jdbc.initialize-schema=never`（默认）→ 部署必须显式建这三表，或一次性临时改为 `always` 启动后再改回。
   fresh 库只有 15 张业务表是**设计如此**，不是迁移缺失。
3. **profile**：默认 profile 需要 `application-local.yml`（被 .gitignore）或等价环境变量；无该文件时启动失败是已知部署前提。
4. **侧车地址**：只认 `app.retrieval.rerank.endpoint`；`app.gpu.sidecar-endpoint` 不存在，Spring 会静默忽略。
5. **OCR**：`app.ocr.enabled` 默认 false；开启前必须准备 `tools/ocr/serve_ocr.py` 与 Paddle GPU venv，并保持 `app.ocr.evict-embedding=true`。

## 4. 已知限制
- OCR v1 不支持 2 列表格（table=false，普通切分）。
- `preemptCount`、`VramWaitTracker`、force 计划均为进程内存态，重启清零；force 重启后回退 auto。
- 重启接管窗口 = 近 `pending-timeout-ms` 内的 PENDING；更旧排队任务放弃，留给 30min 排队超时清扫。
- 抢占无页缓存：续跑从第 1 页重来（日志显式）。
- 取消流 prompt tokens 记 0（成本低估）；completion 已估。
- 取消路径**不发 done 帧**（不是协议限制，是设计短路）：`SseChatStreamSink.send` 在 `finished||cancelled` 直接 return，而 `cancelIfUnfinished()` 先置 `cancelled=true` 再回调；此刻客户端也已 abort、连接断开。刷新靠“（已停止）”半条消息恢复。
- 回收判据不含命令行（Windows JVM 读不到非 Java 进程 commandLine）；改为 v2 PID 文件 + 启动时刻 + 脚本路径 + `GET /health` 四键身份校验。代价：端口被非常规进程占用、或服务不应答该 schema 时，一律 `PORT_OCCUPIED` 交人工清理（fail-closed）。
- **启动校验在服务之后（既有债 + 本批放大）**：`OcrStartupValidator implements ApplicationRunner` → Tomcat 已 bind 并 serving 后才校验，拒绝路径实测窗口 **86 / 96 / 99 / 92 / 2618 / 5121 / 5118 ms**（V1/V6/V7/V7b/V3/V4/V5）。基线同为 `ApplicationRunner`+`@Order(0)` = 既有；其中 ≈5.1s 那两例是本批 `2×2.5s` health 探测放大。修法：`SmartLifecycle` + `getPhase()` 取 `Integer.MAX_VALUE - 100`（早于 Tomcat 的 `WebServerStartStopLifecycle`），**下一代批次**。
- **Milvus 历史孤儿**：`kb_chunks` 实查 836（`row_count` 含已删实体，不可用）vs MySQL 647 → 189 条；`kb_chunks_v2` 1301 vs 654 → 含已删 kb=1 的实体。**S46 清理候选**，未动。
- **`RecallController` 注释与实写不符（本批已修）**：原 `:18` 写“不产生任何持久化数据”，实际检索链路会**异步**写一条 `qa_trace`（`traceId` 随响应返回）；本批已改为“会异步写一条 `qa_trace` 埋点，不写文档/知识库类数据”。

## 5. 下一阶段建议
- S46 独立测试补 v2 四臂/浏览器 E2E 与逐题 lose 对照；
- 2 列表格/合并单元格表格引擎（PP-Structure 可切换）作为后续能力项。
