# P1.2 收口报告（S44 工程债 + S46 回归）

> 2026-12-23 ｜ 分支 `feature/p1.2` ｜ HEAD `b4832ca`（S44 第 1 批 `5cf6361` + 第 2 批 `b4832ca`，均已提交并推送）
> 本文件随每批更新，数字一律写绝对数并标树（v2/v4）；§2 的 99 题与浏览器 E2E 是**独立测试层**在最终 code 态（`5cf6361`）的实测，不是自证。

## 0. 范围声明（先看这条，别把“收口”读成“全做完”）

**P1.2 只完成了 OCR 与 GPU 这一条线**，不是 P1 全部 15 项收口：

- **已完成**：G1 混合检索、G2 精排（默认关）、G3 改写（默认关）、G8 流式+引用+反馈、G10 OCR（MVP）、G11 可观测（部分；成本报表当时无接口）。
- **未开工**：G5 文档/分段 ACL、G6 组织/部门、G7 SSO、G12 审计扩展、G14 权限一致性 —— 全仓对 `oauth2`/`saml`/`ldap`/`department` 等**零命中**，属企业权限线，排期在后。
- **未开工**：G9 连接器（外部数据源）、G13 持久任务队列（无 `document_task` 表、无 Redis Stream）、G15 开放 API。
- **已下结论（未达标）**：G4 评测 —— “Recall@5 ≥ 0.85 / +10pp”两项都没达成，v2 实测 recall@5 = 0.5696，正式结论与原因见 `docs/p1-1-metrics-conclusion.md`。

多会话问答属 P0/P1.1 既有能力，不在 P1.2 新增项内。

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

## 2. S46 回归（含独立验证层）

### 2.1 自动化闸门
| 项 | 数字 | 来源 |
|---|---|---|
| 后端 `clean test` | **441 / 0 / 0 / 0** BUILD SUCCESS（106s） | 组长（`_leader\logs\gate_s44_batch2_d.log`）+ 开发独立跑（441 / 01:36）+ 测试方独立 clean 跑（02:05）三方一致 |
| 前端 `npm run build` | rc=0，built 9.96s（仅既有 chunk 体积 warning） | 独立验证层复跑 |

441 与中间态 439 的差已逐类闭合：只有 `OcrStartupValidatorTest` 12 vs 10（v4 树多 `ownScriptProcessThatDoesNotAnswerHealthIsNotKilled`、`reclaimKillsOrphanDescendantsHoldingPort`）。**439 是 v3 树，不引用、不背书。**

### 2.2 v2 评测（99 题，tree `5cf6361`）
| 指标 | 值 | 门槛 | 余量 |
|---|---|---|---|
| passed | 45 | 45 | **0** |
| recall@5 | 0.569620253164557 | 0.5696 | **0** |
| mrr@5 | 0.484810126582278 | 0.4848 | **0** |

**三条都正好压线、没有余量** → S46 之后任何召回侧改动都必须重跑这三项。

逐题对照（同树同库同 dump 跑两遍 + 与 S44 的 base_run1/base_run2 比）：
- `LOSE=0 REGRESS=0 WIN=0 orderDiff=0`，395 个 hit score 位 `maxdiff=0.0`，四个 summary 指标逐位相等。
- 失败 **54** 题（9 普通 + 20 应拒答 + 3 SYN + 22 MH），在两树两遍都失败、题号与名次逐项相同 → **无一道本批新变差**。
- 与 v2-A 有两处差异：`D04` rank 4→5（passed 仍 True）、`MH-15` rank 5→None（两遍都 False），分差 ≈1e-3、`expected_spans` 相同 → 浮点排序抖动，不是回退。

### 2.3 真浏览器 E2E（五条）
上传 / 问答 / 拒答 / 表格 / 停止生成 全真 Chrome，截图 11 张。停止生成实测：SSE 74 个 delta **无 done 帧**、客户端 `AbortError` 收尾、尾部逐字「（已停止）」、ASSISTANT 里带该尾巴**恰好 1 条**、`qa_usage` `partial=1 (prompt=0, completion=74)`。
反向对照（不取消的完整流）：`partial=0`、`p=689 / c=84 / t=773`，`total == prompt+completion` 严格成立，且 `answer_chars/1.5 = 120.7 ≠ 84` → 证明不是估算值、没走 partial 分支。

### 2.4 数据与红线
- **线上库**（组长独立查 + 测试方独立查，两次数字一致）：`flyway` 末条 **V13 / success=1 / 13 条历史**、**18 表**、`document` **26**、`document_chunk` **647**、`document` 上 `ocr*` 列 **0**、知识库 **6**。本批**零 DDL/零写入**。
- **临时库**：删前实测 `spring_ai_rag_agent_manage%` = **21 个**（原清单 18 + 本批自建 `s46_e2e`/`s46_eval` + 历次遗留），逐个说明去留后 **DROP 19 / 留 2**（线上库 + `s44v_ab`），逐个 DROP 逐个确认。组长那次闸门又重建的 `_test` 也已在收尾 DROP，**当前只剩 2 个**。`spring_ai`(6 表)、`spring_ai_agent`(3 表) 不属本项目，未碰。
- **Milvus**（`query_iterator` 按主键实查，采样 2026-12-23）：`kb_chunks` **837**（主键 `doc_id`；MySQL 647 → 孤儿 **190**）、`kb_chunks_v2` **1302**（主键 `id`；孤儿 **655**）。**本批增量 0**；相对 S44 的 836/1301 各 +1 已查实为测试方 S44 阶段 08:25 的探针（docId `2135532282019676161` = `m3_01.pdf`，落在 `s44v_ab`，该文档不在线上库）。**13 个历史集合已删，集合总数 18 → 5，详见 §7。**
- **不在本项目名下的**：MySQL `spring_ai` / `spring_ai_agent`，Milvus `movies`(3) / `vector_rag_docs`(11) —— 一律未动。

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
- **Milvus 历史孤儿（仍在生产集合里，未清）**：`kb_chunks` 实查 837（`num_entities`/`row_count` 含已删实体，不可用）vs MySQL 647 → **190**；`kb_chunks_v2` 1302 vs 647 → **655**（孤儿集中在 kb `…125825` +402、`…424833` +205、`1` +48；活跃 3 个 kb 差 0）。数字是**状态量**（同一批集合被所有实验共用），引用必须带采样时刻并重测。**孤儿未清理**，见 §7。
- **`clean test` 会重建 `_test` 库**：`src/test/resources/application-test.yml:12` `createDatabaseIfNotExist=true` + Flyway 迁到 V14 → 每跑一次闸门就多出一个 `spring_ai_rag_agent_manage_test`（18 表、空数据）。本轮组长自己那次闸门就造了一个，收尾已 DROP；**这不是残留 bug，但每次收尾必须再删一次**。
- **历史对照集合已不可恢复**：13 个历史 Milvus 集合于 2026-12-23 删除（§7），`kb_chunks_s31`(645) 与生产集合的数据集差无从现场比对；将来要把 top5 顺序当契约，必须先固定一份"集合并发快照 + 副本库 dump"，不能再靠历史集合。
- **`RecallController` 注释与实写不符（本批已修）**：原 `:18` 写“不产生任何持久化数据”，实际检索链路会**异步**写一条 `qa_trace`（`traceId` 随响应返回）；本批已改为“会异步写一条 `qa_trace` 埋点，不写文档/知识库类数据”。

## 5. 下一阶段建议
- **召回侧无余量**：passed/recall@5/mrr@5 三条都压线，任何召回、分块、rerank、embedding 改动必须先重跑 99 题三项，否则等于悄悄破线。
- **孤儿治理做成代码级能力**：不要在控制台手工删集合；按 `kb_id` 定向清理（回收已删知识库的向量），并把"每个隔离库对应独立向量集合"写进测试规范 —— 根因是隔离库不隔离向量库。
- **fail-open 修法**：`OcrStartupValidator` 从 `ApplicationRunner` 改 `SmartLifecycle` + `getPhase()=Integer.MAX_VALUE-100`，把 86ms–5.1s 的拒绝窗口收到 0。
- **2 列表格/合并单元格表格引擎**（PP-Structure 可切换）作为后续能力项。
- **测试基建小债**（第 3 批候选）：`PortSleeper` 改进程内 `ServerSocket` 占端口（外部助手进程是唯一能锁死 `target` 的东西）、`OcrPidFile` 挪出 `target/`、`OcrTaskService.start` 外层 try 拆开清扫放 finally。

## 6. 本批独立验证的自我披露（不藏在脚注）
1. **HOLD 后测试方重新起过两次环境**：清理令把 `s46_e2e` 删了，而当时 `stopcheck.py` 输出未落盘 → 「库里落（已停止）」与「拒答不写 qa_usage」两条手上零证据。它没有用记忆顶，改用同配置新隔离库重取，跑完即 drop、端口/进程全收。这属超出「HOLD 后不动」的动作，一并记录。
2. **库数是 21 不是 18**：多出来的是本批自建的 `s46_e2e` / `s46_eval` 与历次遗留，不是漏、也不是另开了库。
3. `per_question_table.md` 末行有历史 GBK 乱码；未采信脚本自报，改用 JSON 重算差异 = 0/99。
4. **控制台那条 404 是 harness 自伤，不是产品缺陷**：`e2e_stage2.cjs:93` 打了 `GET /api/admin/usage/summary`，全仓 `usage/summary` 命中 **0**（组长独立 grep 复核）→ 该接口根本不存在。

## 7. Milvus 集合处置：**已删 13 个**（组长指令自相冲突，如实记录）
**事实**：13 个历史集合**已经删掉了**（2026-12-23 上午），`list_collections` 从 18 降到 5：
```
生产（保留）      kb_chunks 837    kb_chunks_v2 1302
E2E（保留、清空） kb_chunks_e2e 0
非本项目（未动）  movies 3        vector_rag_docs 11
```
drop 前 13/13 实体数与组长清单逐项对齐（`kb_chunks_e2e_t4` 6、`s11_v1` 398、`s15fresh_v1` 0、`s17b_v1` 0、`s17c_v1` 0、`s20` 1、`s22` 0、`s26` 0、`s31` 645、`s41_base` 645、`v2_s11` 398、`v2_s31` 645、`v2_s41_base` 645），每个都先存 `describe_collection` 全 schema → `_run_s46/milvus_drop_evidence.json`。drop 后生产两个集合 **837 / 1302 一位未变**。

**这是我的指令冲突，不是执行方越界**：我先下过"删 13 个"的令，随后复核后改口"本批不删"（理由见下），但改口到达时删除已经在跑完了。**改口无效，按事实记删除已完成**。

**改口时那三条理由仍然成立，只是已无法挽回**：
1. `s31` / `_s41_base` / `_s11` 是 S37 / S41 / S11 指标复算的对照集合；
2. 孤儿 190 / 655 的根因是「隔离库不隔离向量库」，手工删集合只掩盖现象；
3. 删除不可逆。

**代价与补偿**：
- `_s31` 副本库同日已随清理删除、库里也没有 dump → **S37 / S42 的历史指标今后只能引用已落盘的 JSON 与报告数字，不能现场复算**。`docs/eval/*.json` 里的 `collection: kb_chunks_s31` 字段保留为**数据溯源标注**，明确标注该集合已不存在。
- `kb_chunks_e2e` 清回 0：那 5 条分别指向已随 `s46_e2e` 删掉的 doc（2 条停止探针 KB + 1 条拒答探针 KB 等），是真孤儿；集合本身保留，符合 README 的"独立空集合"。**这 5 条已不可恢复**，但都是本轮探针数据，不含产品数据。
- 孤儿 190 / 655 **仍在生产集合里**，按下一条处理。

**不变的一条**：孤儿不要靠"删集合"解决，按 `kb_id` 做代码级定向清理（§5）。下次要重做基线，必须同时留"集合快照 + 副本库 dump"，不能只留集合名。

**方针生效时点**：以上"不再手工删集合"的决策**自下一批起生效**；本批已发生的事实以本节为准，不要读成"集合还在"。

**裁定：不做重建。** 重建 `s31` / `s41_base` / `s11` 理论可行（这 5 个 kb 仍在线上库，差集为空），但要重跑 embedding → **花真钱，且产出只能叫"新算的近似版"，不能逐位复核**；`s11_v1`(398) / `s41_base`(645) 对应的库快照版本与 embedding 模型版本也已无把握。结论：**接受既成事实**，历史指标以已落盘 JSON 为准，将来要复核就重算近似值并显式标注"重建版"。等真需要时再单独立项、单独批预算。
