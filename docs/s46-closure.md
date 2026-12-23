# P1.2 收口报告（S44 工程债 + S46 回归）

> 2026-12-23 ｜ 分支 `feature/p1.2` ｜ HEAD `414cc49` 之后工作区草案（未 commit）
> 本文件为 S44 第 1 批初稿；v2 评测与浏览器 E2E 由独立测试在后续批次补跑，数字以最终 code 态为准。

## 1. 工程债处置（S44）

| # | 债 | 处置 |
|---|---|---|
| 1 | 取消流 token=0 | 不改。partial 无 usage 时按已产出文本 chars/1.5 估 completion；prompt 仍 0 是已知低估 |
| 2 | 取消不落 ASSISTANT | 已改 `ChatService.cancelHandler`：落“原文+（已停止）”，CAS 保证一次 |
| 3 | 取消无 done 帧 | 不改。①客户端 Abort → 连接关闭 → 服务端 SSE 物理无法再落帧；②前端「停止生成」用 AbortController，已有断言 abort 后 console error 为空；③刷新能恢复靠第 2 条「（已停止）」半条消息。不做假 done |
| 4 | SSE 断连日志噪音 | S43 已修（DEBUG，不 ERROR） |
| 5 | 同一 kb 两次 select | 已改 `QaConfigService.effective(kbId)` 单次查询返回 row；`RecallService` 用 `RetrievalPolicyResolver.from(row, props)`。`resolve(Long)` 主链路零调用、测试仍引用 → 标 `@Deprecated`，不删 |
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
| 17 | 自家 OCR 孤儿 | 已改：PID 文件 `target/.ocr/serve_ocr-<port>.pid`（target 已 gitignore），launcher 启动写、正常停止（`stopAndAwaitFree`/`@PreDestroy`）删；`OcrStartupValidator` 仅当 command 非空且含 python 才回收，command 空白 fail-closed 不杀不删、报 PORT_OCCUPIED 并给 pid/路径/人工命令；PID 复用为其他可执行文件只清陈旧文件。人工清理：删 PID 文件或按日志 `taskkill /PID <pid> /F` |
| 18 | 重启只接管近 5min PENDING | **设计取舍（防误捞）**：把真该失败的久等任务捞回来会掩盖问题。重启时超过 `pending-timeout-ms` 的 PENDING 不接管 → 最终由 30min 清扫判「OCR 排队超时（30 分钟未开始）」→ 用户应重新上传，或等空闲后点「OCR 重识别」重试 |
| 19 | VramWaitTracker/plans 内存态 | 已知限制，重启清零；不加表 |
| 20 | updated_at=NOW() | 保留防御性写法；当前 DDL `on update CURRENT_TIMESTAMP` 下该变异物理不可观测，已在 `OcrStateWriter` 注释写明 |

## 2. S46 回归（本批已跑）
- 后端：`mvn -o -pl spring-ai-rag-agent-manage-admin -am clean test` = **431 / 0 / 0 / 0**（起点 426）。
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
- 客户端 abort 后无法下发 done 帧（SSE 物理限制），刷新靠“（已停止）”消息恢复。
- 孤儿自动回收只在 `command` 含 `"python"` 时生效；若运维把 `ocr.sidecar.command` 配成打包 exe（命令无 python 字样），PID 复用/孤儿场景一律只能报 `PORT_OCCUPIED` 交人工清理（fail-closed 的代价）。

## 5. 下一阶段建议
- S46 独立测试补 v2 四臂/浏览器 E2E 与逐题 lose 对照；
- P2：`RetrievalPolicyResolver.resolve` 在无测试引用后删除；
- 2 列表格/合并单元格表格引擎（PP-Structure 可切换）作为后续能力项。
