# P1.2 v2 检索评测对比报告（A / E / F / C′）

> 日期：2026-12-19 ｜ 题库：`golden-set-v2` 99 题（唯一 span 106/106）｜ 副本库：`spring_ai_rag_agent_manage_s31`

> 冻结构建：`spring-ai-rag-agent-manage-admin/target/spring-ai-rag-agent-manage-admin-0.0.1-SNAPSHOT.jar` ｜ SHA256 `f54d8a8eac7816d72a12a368dbcac3cc880c97da54c448b15647406e6308c06d` ｜ mtime `2026-12-19 15:03:27`（早于评测；已用解包类哈希比对 EvalService/QaFeedbackService/ChatSessionService 与 `target/classes` 全等）

> 隔离：Milvus `kb_chunks_s31`（645 行）/ `kb_chunks_v2_s31`（645 行，rebuild ready=true）；线上库评测前后 `flyway MAX=7 / 12 表 / 645 chunk` 未变。


## 1. 四臂主表（99 题；20 no_answer；79 answer）

| 臂 | 配置（运行时覆盖） | Recall@5 | MRR@5 | nDCG@5 | P50 | P95 | 系统拒答正确 | rerank 实际生效/静默降级 |
|---|---|---:|---:|---:|---:|---:|---:|---:|
| A vector | vector；rerank off；threshold 0.5/0.6；topN 5/6/8 | 57.0% | 0.4880 | 0.5082 | 48ms | 69.0ms | 9/20 | — |
| E hybrid | hybrid（w=1:1,k=60,seat=true）；rerank off | 55.7% | 0.4475 | 0.4706 | 51ms | 70.3ms | 0/20 | — |
| F vector+rerank | vector；rerank on（512/4000/2000ms, maxCand=32） | 58.2% | 0.4842 | 0.5087 | 1002ms | 2125.8ms | 9/20 | 58/89（降级 31） |
| C′ hybrid+rerank | hybrid + rerank on（同 F） | 54.4% | 0.4390 | 0.4614 | 57ms | 2093.1ms | 0/20 | 15/99（降级 84） |

> F/C′ 的 rerank 因 2000ms 超时触发熔断，表中是**混合数据**（部分题已静默降级），不能当作纯 rerank 质量。F 日志 rerank 失败 10 次 / 熔断 1 次；C′ 失败 5 次 / 熔断 1 次；**干净的 rerank 臂见 §4.1**。
>
> **元数据修正（S32）**：run_baseline 原把 `dataset/profile` 写死为 golden-set-v1/线上库；已改为 `--dataset-label` / `--db-label` / `--collection` 参数，并对 A/E/F/C 的 summary 事后回填为 `golden-set-v2` / `spring_ai_rag_agent_manage_s31` / 对应 s31 集合（依据启动日志），manifest 已注明。


## 2. 分层指标（Recall@5；probe 单列不计门槛）

| difficulty | 题数 | A | E | F | C′ |
|---|---:|---:|---:|---:|---:|
| direct | 8 | 87.5% | 87.5% | 100.0% | 87.5% |
| paraphrase | 39 | 84.6% | 79.5% | 82.1% | 79.5% |
| table | 4 | 25.0% | 100.0% | 50.0% | 75.0% |
| multi_doc | 14 | 0.0% | 0.0% | 0.0% | 0.0% |
| multi_segment | 13 | 23.1% | 7.7% | 23.1% | 7.7% |
| no_answer | 20 | 45.0% | 0.0% | 45.0% | 0.0% |
| probe | 1 | 100.0% | 100.0% | 100.0% | 100.0% |

> `no_answer` 行是正确拒答率；`probe`（MKB-02）仅作 kb 隔离探针，Rec=1.0，不计入任何门槛。


### 2.1 多跳 partial coverage（至少命中 1 个 span；与 all-spans 严格口径分开）

| 类别 | A | E | F | C′ |
|---|---:|---:|---:|---:|
| multi_doc（14 题，至少 1 span） | 8/14 = 57.1% | 8/14 = 57.1% | 9/14 = 64.3% | 8/14 = 57.1% |
| multi_segment（13 题，至少 1 span） | 10/13 = **76.9%** | 6/13 = **46.2%** | 10/13 = **76.9%** | 6/13 = **46.2%** |
| multi_doc+multi_segment（27 题） | 18/27 = 66.7% | 14/27 = 51.9% | 19/27 = 70.4% | 14/27 = 51.9% |

> 严格 all-spans-in-top5 口径下 multi_doc 四臂均 0（每题 2 个必中 span 且跨文档），不能直接推出“语料问题”；partial 口径显示 multi_doc 仍有 57–64% 的部分覆盖，而 **hybrid 把 multi_segment partial 从 76.9% 打到 46.2%**——这是实质回退。

## 3. 拒答双口径（answerable_truth = 20 题无答案）

| 臂 | 语料有答案题数 | 真无答案题数 | 系统拒答（返回 0 命中） | 系统拒答率 | 无答案却返回命中的题号 |
|---|---:|---:|---:|---:|---|
| A vector | 79 | 20 | 9/20 | 45.0% | NA-01, NA-02, NA-03, NA-04, NA-05, N06, N07, N08, N09, N12, N16 |
| E hybrid | 79 | 20 | 0/20 | 0.0% | NA-01, NA-02, NA-03, NA-04, NA-05, N06, N07, N08, N09, N10, N11, N12, N13, N14, N15, N16, N17, N18, N19, N20 |
| F vector+rerank | 79 | 20 | 9/20 | 45.0% | NA-01, NA-02, NA-03, NA-04, NA-05, N06, N07, N08, N09, N12, N16 |
| C′ hybrid+rerank | 79 | 20 | 0/20 | 0.0% | NA-01, NA-02, NA-03, NA-04, NA-05, N06, N07, N08, N09, N10, N11, N12, N13, N14, N15, N16, N17, N18, N19, N20 |

> 结论：S29 预测的「20 题里 11 题仍返回命中」在 **A/F 精确复现（11 题）**；E/C′ 因 BM25 无阈值过滤，**20/20 全部返回命中**，系统拒答率为 0。拒答判据是“返回 0 条命中”，不是相似度 0.65。


## 4. lookup_table 子集（T01–T04、M01）

| 臂 | 命中（passed） | 明细（id: pass@rank） |
|---|---:|---|
| A vector | 1/5 | T01:✓@2, T02:✗@None, T03:✗@None, T04:✗@None, M01:✗@None |
| E hybrid | 4/5 | T01:✓@2, T02:✓@2, T03:✓@5, T04:✓@2, M01:✗@2 |
| F vector+rerank | 2/5 | T01:✓@5, T02:✓@3, T03:✗@None, T04:✗@None, M01:✗@None |
| C′ hybrid+rerank | 3/5 | T01:✓@5, T02:✓@2, T03:✗@None, T04:✓@2, M01:✗@2 |

> 这 5 题测“能否召回答案速查表”，不是原文事实；解读时应与事实题分开。M01 已降级为定位题（Q25+Q36），四臂均未通过（E 命中 rank2 但 all 模式需要 Q36）。


## 4.1 rerank 干净臂（S32：F-full 上限 / F-budget CPU 可行档）

- sidecar 冷启动 warm-up：2 次（20 文档×500 字）耗时 **4865.8 / 4635.6 ms**，先预热再评测。
- char-budget 单请求探测（每档 3 次，rerank_ms）：
  - 800 → [265, 272, 365]；1200 → [598, 649, 688]；**1600 → [716, 704, 812]**（全部 <2000ms、0 失败），选 **1600** 为最大可行档。

| 臂 | 配置 | Recall@5 | MRR@5 | nDCG@5 | 端到端 P50/P95 | rerank 段 P50/P95 | 实际生效/降级/熔断 |
|---|---|---:|---:|---:|---:|---:|---:|
| **F-full（质量上限）** | vector；rerank on；timeout **20000ms**；budget **4000**；512 字 | **62.0%** | 0.4907 | **0.5261** | 1479 / 2429ms | 1478 / 2207ms | **89/89 有命中题**；0 / 0 |
| **F-budget（CPU 可行档）** | vector；rerank on；timeout **2000ms**；budget **1600**；512 字 | **54.4%** | 0.4888 | 0.5061 | 649 / 1177ms | 585 / 1032ms | **89/89 有命中题**；0 / 0 |

> 两臂均为**干净数据**：89 个有命中题全部真正 rerank；10 个无命中题不可 rerank；失败/熔断/降级均为 0。

**F-full 分层**：direct 100% / para 82.1% / table 50% / multi_doc 0 / multi_segment 46.2% / no_answer 45%。
**F-budget 分层**：direct 87.5% / para 82.1% / table 25% / multi_doc 0 / multi_segment 15.4% / no_answer 45%。

> 两臂系统拒答均为 **9/20**；lookup_table：F-full **2/5**、F-budget **1/5**。

## 4.2 rerank 归因拆解（控制臂 D：深池 + identity 不重排）

- **D 臂生效证据**：identity stub 收到 **89** 次 `/rerank` 请求（每题一次，仅 89 个有命中题；10 个无命中题不调用）；分数严格递减、无失败/0 熔断；D 的 `rerankedCount>0` = **89/89**，0 降级。
- k 由 top20 候选按 `RecallService` 的 charBudget/perDoc 逻辑复算；D 的 stub 收到文档数分布与 budget4000 的 k 分布一致（中位 9、最大 15），可反证 k 口径与线上一致。
- D 的 99/99 题 **top5 与 A 完全一致**（同一 query/集合；深池 topK=20 的 dense 前 5 与 A 的 topK=5 相同）。

| 臂 | 池/重排 | Recall@5 | 通过题 | MRR@5 | nDCG@5 | P50/P95 |
|---|---|---:|---:|---:|---:|---:|
| A | 浅池 topN，无 rerank | 57.0% | 45/79 | 0.4880 | 0.5082 | 48 / 69ms |
| **D** | **深池 20，identity 不重排** | **57.0%** | **45/79** | **0.4880** | **0.5082** | **48 / 70ms** |
| F-full | 深池 20 + rerank（budget 4000） | **62.0%** | **49/79** | 0.4907 | 0.5261 | 1479 / 2429ms |
| F-budget | 深池 20 + rerank（budget 1600） | 54.4% | 43/79 | 0.4888 | 0.5061 | 649 / 1177ms |

**拆解等式（以逐题 passed 集合计算）**：

| 效应 | 等式 | 题数（79 answer） | pp | 逐题明细 |
|---|---|---:|---:|---|
| **池深效应** | D − A | **0** | **0.00pp** | 99/99 题 top5 完全一致 |
| **rerank 净效应（上限）** | F-full − D | **+4** | **+5.06pp** | 7 胜（D06/MH-14/MH-16/MH-17/MH-21/P07/T02）/ 3 负（MH-20/P09/SYN-22） |
| **rerank 净效应（CPU 可行）** | F-budget − D | **-2** | **-2.53pp** | 0 胜 / 2 负（MH-20/P09） |
| F-full − F-budget | 同池不同 budget | **+6** | **+7.59pp** | 7 胜/1 负；其中 **5 个胜题是 budget1600 的冻结尾部题** |

**k（送 rerank 的候选数）与冻结尾部**（深池 top20 逐题计算；10 题无命中，k=0）：

| budget | k 分布 | k 中位/最大 | “正确答案只在 k 之后”的题数 | 说明 |
|---|---|---:|---:|---|
| 1600（F-budget） | 0:10, 1:7, 2:6, 3:14, 4:26, 5:21, 6:13, 7:2 | 4 / 7 | **12** | D06/P03/P07/P08/T02/M02/MH-01/MH-05/MH-06/MH-16/MH-17/MH-23；**这 12 题在 F-budget 全部失败** |
| 4000（F-full/D） | 0:10, 1:7, 2:6, 3:1, 4:3, 5:7, 6:2, 7:2, 8:6, 9:9, 10:10, 11:17, 12:7, 13:6, 14:4, 15:2 | 9 / 15 | **3** | P03/P08/MH-05（四臂均失败） |

- **冻结尾部结构性证据**：budget1600 的 12 个 tail-only 题在 F-budget 全部失败；F-full（budget4000）在其中 **5 题**（D06/P07/T02/MH-16/MH-17）转为通过——这正是 F-full−F-budget +6 题里 5 题的来源。`RecallService` 把 k 之后的候选原序追加在 rerank 前缀后，因此 budget 小导致 k 小，落在尾部的正确段不可能升到 rerank 前缀之前。
- **仍有 8 题在 top20 深池中完全没有期望 span**（T03/T04/M01/SYN-02/SYN-16/SYN-24/MH-07/MH-13）：池深/重排都无法解决，属召回缺失。
- MH-20 是 rerank 的负例：D/A 通过，F-full/F-budget 均失败（rerank 把正确段挤出 top5），不是冻结尾部问题。

## 4.3 S37 候选冻结修复（全池 rerank，GPU）

**改动**：rerank 开启时对池内**全部候选**打分（取消按 char-budget 逐段截断）；`maxRerankCandidates`（默认 32）仅作硬上限，超限计数 `tailTruncated`；`rerank.enabled=false` 分支零改动。

| 臂 | 池深 | Recall@5 | MRR@5 | nDCG@5 | P50/P95 | tailTruncated |
|---|---:|---:|---:|---:|---:|---:|
| A（浅池无 rerank） | topN=5 | 57.0% | 0.4880 | 0.5082 | 48/69ms | — |
| F-full（旧：budget 4000 截断） | 20（实际 k≈9–15） | 62.0% | 0.4907 | 0.5261 | 1479/2429ms | — |
| **F-fix（全池，GPU）** | **20（全部打分）** | **62.0%（49/79）** | 0.4882 | 0.5247 | **72/110ms** | **0** |
| F-fix depth 8 | 8 | 59.5% | 0.4876 | 0.5172 | 69/93ms | 0 |
| F-fix depth 12 | 12 | 60.8% | 0.4886 | 0.5219 | 73/94ms | 0 |
| F-fix depth 16 | 16 | 62.0% | 0.4871 | 0.5241 | 76/102ms | 0 |
| F-fix depth 32 | 32 | 62.0% | 0.4871 | 0.5241 | 78/137ms | 0 |

**GPU 池深曲线**：8→59.5%/93ms；12→60.8%/94ms；16→62.0%/102ms；32→62.0%/137ms。**P95≤1s 的最大池深 = 32**（实际候选 ≤32）；16 已到质量平台。

**CPU 池深（timeout 20s，无降级）**：8 → P50/P95 **1001/1468ms**；12 → **1361/2074ms**；16 → **1449/2705ms** → **CPU 上即使池深 8 也已越过 1s**，结论维持：**CPU 不开 rerank**。

**12 道 tail-only（相对 F-budget budget1600 全失败）救回 6/12**：
- 救回：D06、P03、P07、T02、MH-16、MH-17。
- 未救回：P08（span 在池内 rank14/19，rerank 后仍 <top5）、M02（all 模式两 span 池内 11/20，未同时进 top5）、MH-01（第二 span 不在池内）、MH-05（第一 span 不在池内）、MH-06（第一 span 不在池内）、MH-23（两 span 14/7，未进 top5）。

**F-fix vs F-full**：同为 49/79，但**一进一出**——P03 进（全池纳入 7023，rerank 分 2.25 → rank4）；T01 出（答案表 chunk 011 rerank 分 0.806，被全池新纳入的两条正文 2.26/1.51 挤出 top5）。**T01 是 rerank 对表格行的打分偏好导致，不是冻结 bug**；如需保住表格题，应走 S42/S45 的表格型预设（hybrid 词法通道），不要为它调 rerank 分。

**分层影响（F-fix 相对 F-full，本报告 §2 主表不含 F-fix）**：direct 8/8 持平、paraphrase **33/39（+1，即 P03）**、multi_segment 6/13 持平、multi_doc 0/14 持平、probe 1/1 持平、**table 1/4 = 25.0%（-1，T01 出局，F-full 为 2/4）**。即：**扩大候选池对表格题是负向的**——池越全，正文类候选越容易把答案表挤下去，这与 §5.3「只有 BM25 能把答案表带进 top5」互为印证。

**产物所出 jar**：本节及 GPU/CPU 池深各臂均由 S37 新包 `ED760B16…926D0`（mtime 2026-12-20 00:25:59，`source_head=c32ae43`）跑出；A/E/F/C′ 重跑臂与 S35/S36 用的是旧包 `f54d8a8e…`（`source_head=7888d34`）。两者见 `v2-run-manifest.json` 的 `s37.jar` 段。

**单元测试**：新增「全候选都送 rerank（budget 不再截断）」「硬上限截断尾部且保持原序 + tailTruncated=3」「rerank 关闭忽略硬上限、原序不变」；替换旧的两条 charBudget 用例；全量 **291 tests / 0 failures**。

## 5. 结论三问

### 5.1 hybrid vs vector 在 v2 上的差距

- **E 55.7% vs A 57.0%：-1.27pp（-1 题）**；v1 的 +8pp 在 v2 **未复现**。

- 收益：table 25.0%→100.0%（+75pp，4/4 全中）、lookup_table 1/5→4/5。

- 代价：paraphrase 84.6%→79.5%（-5.1pp）、multi_segment 23.1%→7.7%（-15.4pp）、拒答 45%→0%（20/20 返回命中）；总体上为 -1.27pp。

- 没有任何合理整体门槛被跨过（0.60/0.74 均未达）；hybrid 仅在“表格/答案表优先”的知识库有局部价值，且必须先补拒答过滤。


### 5.2 rerank 的收益/代价（以 §4.1 干净臂回答）

- **（1）质量上限比 A 高多少**：F-full（budget 4000 / timeout 20s）Recall@5 **62.0% vs 57.0%（+5.06pp，4 道题）**；nDCG +0.0179。**拆解后（§4.2）池深效应 = 0（D=A），这 +5.06pp 全部是 rerank 净效应**：F-full−D = +4 题（7 胜 3 负）。
- **（2）2000ms CPU 预算内能拿到多少**：最大可行档 budget 1600 全量 0 降级，但 **F-budget−D = -2 题（-2.53pp）**；**拿不到上限增益，反而倒退**。原因不是模型：budget1600 使 k 中位仅 4，**12 题正确答案落在 k 后的冻结尾部且全部失败**；F-full 提高 budget 后其中 5 题转为通过。
- **（3）P95 是否 ≤800–1000ms**：**否**。F-budget 端到端 P95 **1177ms**、rerank 段 1032ms；F-full P95 **2429ms**（rerank 段 2207ms）。
- **S37 修复后（全池 + GPU）**：F-fix 62.0%（49/79）、P95 **110ms**、tailTruncated=0；与 F-full 同分但一进一出（P03 进 / T01 出）。
- 结论：**当前 CPU sidecar 下 rerank 不值得开**——质量上界 +4 题（rerank 净效应）但 P95 2.4s；CPU 可行档 -2.5pp 且存在冻结尾部结构性缺陷。S31 的 F/C′ 混合数据只是降级证据；C′ 仍为负收益。



### 5.3 按 difficulty 看短板

- **multi_doc（14 题）**：严格 all-spans-in-top5 四臂全 0（每题 2 个必中 span 且跨文档，难）；partial 口径 A/E/C′ 57.1%、F 64.3%——**不能笼统归因“语料问题”**。multi_doc+multi_segment 合计 27 题至少命中 1 span：A 18/27、E 14/27、F 19/27、C′ 14/27。
- **multi_segment partial**：A/F **76.9%**，E/C′ **46.2%**——hybrid 对同文档跨段有实质 -30.7pp 回退；rerank 未改善 hybrid 这一短板（F-full 46.2% 也只与 hybrid 相近，F-budget 15.4%）。
- **rerank 归因**：F-full 的 +4 题全部是 rerank 净效应（池深效应 D−A=0）；budget1600 的 12 个 tail-only 题是结构性短板，不是模型分数差。


- **table（4 题）**：A 25%、F 50%、E 100%、C′ 75%——只有 BM25 能把答案表带进 top5；这是 hybrid 的唯一明确增益。

- **direct/paraphrase**：A/E 87.5%/84.6% vs 79.5%；F direct 100%、para 82.1%。基础事实与同义改写是强项。

- **lookup_table**：A 1/5、E 4/5、F 2/5、C′ 3/5，与 table 结论一致。


## 6. 分层 gate 建议（基于 v2，不沿用 v1 0.74）

| 建议 gate | 阈值 | A | E | F | C′ |
|---|---|---:|---:|---:|---:|
| 总体 Recall@5 基线保平 | ≥0.57 | PASS 57.0% | FAIL 55.7% | PASS 58.2% | FAIL 54.4% |
| 表格召回（若表格是业务关键） | table ≥0.75 | FAIL 25% | PASS 100% | FAIL 50% | PASS 75% |
| 同文档跨段（严格） | multi_segment ≥0.20 | PASS 23.1% | FAIL 7.7% | PASS 23.1% | FAIL 7.7% |
| 多跳部分覆盖 | multi_doc partial ≥0.57 | PASS 57.1% | PASS 57.1% | PASS 64.3% | PASS 57.1% |
| 同文档跨段部分覆盖 | multi_segment partial ≥0.70 | PASS 76.9% | FAIL 46.2% | PASS 76.9% | FAIL 46.2% |
| 答案表召回（若启用） | lookup_table ≥4/5 | FAIL 1/5 | PASS 4/5 | FAIL 2/5 | FAIL 3/5 |
| 拒答（真无答案 20 题） | 系统拒答 ≥9/20 | PASS 9 | FAIL 0 | PASS 9 | FAIL 0 |
| 无 rerank P95 | ≤100ms | PASS 69 | PASS 70 | FAIL 2126 | FAIL 2093 |
| rerank P95 | ≤800–1000ms | — | — | FAIL 2126 | FAIL 2093 |

| 干净 rerank / 归因 | F-full（上限） | F-budget（CPU 可行） |
|---|---:|---:|
| Recall@5 vs A | +5.06pp（4 题） | **-2.53pp** |
| 池深效应（D−A） | **0** | **0** |
| rerank 净效应（vs D） | **+5.06pp（+4 题）** | **-2.53pp（-2 题）** |
| 冻结尾部失败题（budget k） | 3（k=9） | **12（k=4）** |
| 端到端 P95 | **2429ms FAIL** | **1177ms FAIL** |

**建议**：默认仍用 **A（vector）**；hybrid 作为“表格/答案表密集库”的配置项（需满足 table≥0.75 + lookup≥4/5 + 先补拒答过滤 + multi_segment 不回退到 <0.10）；**不推荐** rerank 在 2000ms/CPU sidecar 下默认开启（F-budget P95 1177ms 且 Recall -2.53pp；F-full 质量上限 +4 题但 P95 2429ms），更不允许 hybrid+rerank 同开。`probe`（MKB-02）不进 gate；`multi_doc` 暂不设 gate，先修语料/切分/池深。


## 7. 异常与遗留

- **S31 的 rerank 臂为混合数据**：F 58/89 生效、31 降级；C′ 15/99 生效、84 降级；只作降级证据。S32 已用 warm-up + 放宽 timeout 产出干净臂（F-full 89/89 生效、0 降级/熔断；F-budget 89/89、0 降级/熔断），质量结论以 S32 为准。
- **S33 D 臂**：identity stub 收到 89 次请求（10 个无命中题不调用），D 的 rerankedCount=89/89、0 失败/0 熔断；D 与 A 的 99/99 题 top5 完全一致 → 池深效应为 0。
- **冻结尾部**：budget1600 的 k 分布中位 4、最大 7；12 题答案只在 k 后，F-budget 全部失败；F-full（budget4000，k 中位 9）其中 5 题通过。另有 8 题在 top20 深池完全没有期望 span（T03/T04/M01/SYN-02/SYN-16/SYN-24/MH-07/MH-13）。

- 实际 rerank 配置：S31 F/C′ = **512 字 / 4000 预算 / 2000ms**；S32 F-full = **512 字 / 4000 预算 / 20000ms**；F-budget = **512 字 / 1600 预算 / 2000ms**（题面“2000 字截断”按代码实际是 2000ms 超时）；详见 manifest。

- 元数据回填 before→after：A/E/F/C 原 `dataset=golden-set-v1 / profile=local (database=spring_ai_rag_agent_manage) / collection=null` → 现 `golden-set-v2 / local (database=spring_ai_rag_agent_manage_s31) / kb_chunks_s31|kb_chunks_v2_s31`（依据启动日志；manifest 注明）。

- 冻结 jar mtime 早于评测时间，已用 jar 内 EvalService/QaFeedbackService/ChatSessionService 的 class SHA 与 `target/classes` 逐一比对（全等）；Java 源码在 7888d34 后无改动（工作区仅 docs/tools）。

- 临时 Milvus 集合 `kb_chunks_s31` / `kb_chunks_v2_s31` 与进程已清理；副本库 `_s31` 保留供复验。
