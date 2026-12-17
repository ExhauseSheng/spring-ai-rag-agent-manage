# P1.1-S12 S8 评测 / trace 能力独立真机验收（只验不改码）

> 构建：`s12-freeze.jar`，SHA256 `53F4ABCF68EA73AEBE143EBFC67D67FEF3A3D52C1B1A71077105BE9848A642A6`，02:07:44 打包 → 02:07:54 冻结，全程未重打。源码自打包后未改动（eval 最新 01:30:51、retrieval 00:57:31）。
> 环境：副本库 `spring_ai_rag_agent_manage_eval_codex`；Milvus `kb_chunks` 只读；8089 主验、8090 用于 fresh 空库与隔离复现。live 库全程只读，验收后仍为 V7 / 0 张 eval 表。

| # | 项 | 结果 | 证据 |
|---|---|---|---|
| 1 | 导入幂等 | **PASS** | 1st `200 {"cases":30,"datasetId":"2133625963557744642"}`；2nd/3rd `409 数据集已存在（name+version）`。`eval_dataset`=1、`eval_case`=30，未翻倍。 |
| 2 | runner vs 离线脚本逐题一致 | **PASS** | runId `2133625983426162689`：`recall_at_5=0.64`（16/25）、`mrr=0.39133`、`ndcg=0.48604`，与 `baseline-vector-v1.json`（0.64/0.3913333/0.4860424）逐位相同；`eval_run_case`=30 行，按 qid 比 `passed`+`rank`（null→0）**差异 0 条**，差异题号清单为空。 |
| 3 | trace 分页类型 | **PASS** | `200`，`"total":270,"size":5,"current":1` 全为 JSON number（解析为 int，无引号）；同刻 SQL `COUNT(*) qa_trace`=270 一致。 |
| 4 | 并发互斥 | **PASS** | `threading.Barrier(2)` 同时 POST `/runs`：A=`409 已有评测正在运行`、B=`200 RUNNING`，无双 RUNNING。 |
| 5 | 权限 | **PASS** | 未登录 4 端点（2 GET + 2 POST）全 **401**；`testuser` 调 traces / runs 列表 / runs 详情 / import 全 **403** `无权限`。 |
| 6 | trace 写失败不影响接口 | **PASS** | `RENAME qa_trace→qa_trace_bak` 后 recall **200**、返回 4 hits，仅 WARN `qa_trace 写入失败（不影响检索）…Table doesn't exist`，无 500；回滚后行数无丢失（271→272）。只动副本库。 |
| 7 | V8 在全新空库 | **PASS** | `_fresh` 空库同 jar 起服务：flyway 8/8、MAX=8、17 表，5 张 eval 表齐、`qa_trace` 15 列；import 200（30 题）、recall 200 并实写 1 行 trace。验完 DROP。 |

## 缺陷（只报不修）

**S8V-002（P1，建议提交前修）** `config` 非法值会让 runner 永久卡死并污染全局检索配置。
- 复现：`POST /runs` + `{"config":{"mode":"bogus"}}` → 接口先回 **200 RUNNING**，随后 `eval-runner` 线程抛 `IllegalArgumentException: No enum constant …Mode.BOGUS`；run 永久 RUNNING，此后 `/runs` 全 409（内存锁未回滚），只能重启。隔离 8090 实例上再次复现。
- 根因：`EvalService.java:200` 的 `applyConfigOverride(config)` 在 `try` **之外**，异常时 `finally`（`running.set(false)`+`restoreConfig`）不执行。
- 更严重变体：`{"mode":"hybrid","dense_weight":"abc"}` → `mode=HYBRID` 已写入进程级 `RetrievalProperties`，随后 `toDouble` 抛 `NumberFormatException`，配置**未还原**；实测后续 recall 变成 `mode=HYBRID usedHybrid=true`，真实问答被污染。
- 建议：`applyConfigOverride` 移入 try、先校验再改、非法值返 400；`finally` 无条件 `running.set(false)`。

**S8V-001（P2，文档契约）** import 必填 `name`，golden 顶层是 `dataset`；按 JavaDoc 示例 `@golden-set-v1.json` 直传返 `400 name 不能为空`，与「形状一致」矛盾。需 `@JsonAlias("dataset")` 或改文档。本次用转换后 body 完成。

## 结论与复验

7/7 PASS；runner 逐题零差异，V8 空库可自愈。**1 条 P1（S8V-002）建议 S8 定稿前修**；S8V-001 为文档级。

复验（02:20，同 jar）：并发 A 200 / B 409；runId `2133628461345460226` 同得 0.64/16-25/差异 0；traces `303/5/1` 全 number 且与 SQL 303 一致；RENAME 后 200 且 303 行无损；V8 空库 8/8、5 表齐、trace 实写 1 行；S8V-002 在 8090 复现（200 + 永久 RUNNING）。

清理：8089/8090 已停、`_eval_codex_fresh` 已 DROP、live 库零写入、源码未改、未 commit。
