# S41 前置基线：默认配置（无 rerank）在线问答延迟

> ⚠️ **2026-12-22 事后降级（组长，按独立验证结论修正）：本文件的首字/总耗时数字是「单次采样」，不是阈值。**
> 独立验证（`docs/s41-verify.md` §10.2）用同一套题、同一脚本、默认配置复跑，`meta` P50 落在 **567–691**，
> **本基线的 559/679 无法复现**；已排除侧车、embedding 冷启动、召回段（43–162ms）、DeepSeek 首包（157–341ms）。
> 结论：**这两个数字受 LLM 侧波动支配，不能当硬阈值**（10 题样本下 P95 数值上等于 max，单题抖动即可判死）。
> **S41 判"在线无劣化"的主证据改为结构性证据**：`gpu-probe` 线程的工作从不出现在 `http-nio-*` 线程上
> （见 `s41-verify.md` §2，含线程栈原文）。计时数字降级为佐证。
> 下文原有的"首字 P95 ≤ 659 / 总耗时 P95 ≤ 779"仅作**历史记录**保留，不要再拿来卡验收。

> 冻结于 **2026-12-22 13:22–13:40**，代码态 `4392bcc8604f9429dbf0222e8115c7329a63864d`。
> 用途：S41（显卡自动开关化 + 显存仲裁）的**回归判据**。S41 改完后必须用同一套题、同一集合、同一会话策略复跑并对比。
> 采集：测试工程师（独立 worktree `wt-s41-base`，端口 8094），组长复核口径。

## 快照头
| 项 | 值 |
|---|---|
| HEAD | `4392bcc8604f9429dbf0222e8115c7329a63864d` |
| jar | `spring-ai-rag-agent-manage-admin-0.0.1-SNAPSHOT.jar` |
| jar SHA256 | `8EC42C44…DF580E1` |
| jar mtime / 进程启动 | `13:22:05` / `13:25:31`（jar 早于运行，字节码即源码态） |
| 端口 | 8094（后端） |
| 数据库 | 副本 `_s41_base`（mysqldump 完整克隆 + Flyway 补到 V8–V13，18 表、645 chunk、2 个 CASCADE 外键在） |
| Milvus collection | `kb_chunks_v2_s41_base`（与 `kb_chunks_s31` 同源，同 query top5 距离逐位一致 0.7109/0.6233/0.5901…） |
| LLM | DeepSeek 官方 `deepseek-chat`（`app.llm.provider=deepseek` 默认） |
| 检索配置 | `rerank.enabled=false`，无侧车（8010 未监听） |

## 1. 逐题明细（流式，逐题重置会话，间隔 5s）
| 题号 | 类型 | 首字 ms | 总耗时 ms | 拒答 | 召回 hits |
|---|---|---|---|---|---|
| D01 | 可答 / 直问 | 559 | 630 | 否 | 5 |
| D02 | 可答 / 直问 | 492 | 522 | 否 | 5 |
| P03 | 可答 / 改写 | 497 | 679 | 否 | 5 |
| T01 | 可答 / 表格 | 542 | 556 | 否 | 5 |
| SYN-05 | 可答 / 改写 | 508 | 578 | 否 | 1 |
| T02 | 表格（下游拒答） | 465 | 466 | **是** | 5 |
| T03 | 表格（下游拒答） | 516 | 517 | **是** | 5 |
| NA-01 | 无答案 | 440 | 440 | 是 | 1 |
| NA-05 | 无答案 | 543 | 543 | 是 | 2 |
| N06 | 无答案 | 502 | 502 | 是 | 2 |

## 2. 基线数值（nearest-rank）
| 口径 | 首字 P50 | 首字 P95 | 首字 max | 总耗时 P50 | 总耗时 P95 | 总耗时 max |
|---|---|---|---|---|---|---|
| 全 10 题 | 502 | 559 | 559 | 522 | 679 | 679 |
| 5 道真可答 | 508 | 559 | 559 | 578 | 679 | 679 |
| 5 道拒答 | 502 | 543 | 543 | 同首字 | 543 | 543 |

**召回耗时（trace，不含 LLM）**：`recall_ms` 124–167。

## 3. 「今天就是无 rerank」的侧证
```
curl -sS --max-time 5 http://127.0.0.1:8010/health
curl: (7) Failed to connect to 127.0.0.1:8010 after 0 ms: Could not connect to server   exit=7
```
- 10 题问答全部 200 且正常出字；
- 库侧 63 条 `qa_trace`：`SUM(rerank_applied)=0`、`SUM(retrieval_mode='VECTOR')=63`、`MAX(rerank_ms)=0`。

## 4. embedding 冷启动/重预热真数（修正 S41 方案里的估值）
```
PS_BEFORE_COLD {"models":[{"name":"qwen3-embedding:0.6b",...,"size_vram":1220458577,...}]}
PUT /api/generate {"model":"qwen3-embedding:0.6b","keep_alive":0}  → 等待 3s
PS_COLD_NOW  {"models":[]}
D02-COLD  first=4083ms total=4093ms chars=35
PS_AFTER_COLD {"models":[{"name":"qwen3-embedding:0.6b",...,"size_vram":1220458577,...}]}
D02-HOT   first=573ms total=721ms chars=35
```
- 同题同会话策略：**重预热 ≈ 3510 ms**；跨轮再测 4417 − 430 ≈ **3990 ms**。
- 结论：方案里的 `embedding-rewarm-ms: 10000` **高估 2.5–2.8 倍**，已改为 **5000**（4.0s + 25% 余量）。
- 冷启动只影响时间，不影响答案（同一 D02 均为 35 字，答文本一致）。

## 5. S41 回归判据（组长定，开发自检 + 测试复核都用这个）
- 同 10 题、同集合、同会话策略，`rerank.enabled=false` 下：
  - 首字 P95 **≤ 659 ms**（559 + 100）；总耗时 P95 **≤ 779 ms**（679 + 100）；
  - 单题劣化 **≤ +10%**；超出必须解释（磁盘 / 模型 / 集合任一变化即不可比）。
- 必须断言 `qa_trace` 仍是 `rerank_applied=0 / retrieval_mode=VECTOR / rerank_ms=0`（证明默认路径确实没走 rerank）。
- **表格题 T02/T03/M01 的"检索排不上→生成层拒答"是既有事实**（与 `docs/eval/v2-A.json` 的 table 1/4、multi_doc 0/14 一致）。
  S41 **不许顺手修好**这三题，否则差异归因错乱；如有变化必须单列解释。

## 6. 顺带记录的既有事实（非 S41 引入）
1. 表格题答案块在完整排序中位次 T02=8 / T03=60 / M01=15、39，top5 取不到 → 生成层拒答。
2. **V7 旧库 + 新代码启动会 500**（`Unknown column 'retrieval_mode'`，V13 加的列）。
   线上库当前是 V7，**升级必须先跑 Flyway 再换 jar**；旧 jar 跑 V7 库不受影响。
3. `docs/eval/v2-A.json` 用的是 `kb_chunks_s31`，本次用 `kb_chunks_v2_s41_base`，两集合同源不影响结论。

## 7. 清理
- 8094 已停（pid 29904 已退出）；8088/5173/8091/8011/8092/8012 全程未触碰。
- 线上库 `spring_ai_rag_agent_manage` 验前/验后各快照一次，完全一致：
  `flyway_max=7 applied=7 tables=12 chunks=645 qa_trace|qa_feedback|eval_* = 0`。
- 副本库 `_s41_base` 保留供 S41 验收对比。