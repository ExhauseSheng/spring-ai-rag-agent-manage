# P1.1-S5 v2 联合验证：S10 修复后的四臂（A / E / F / C′）

> **状态**：终稿。口径按 lead 裁决锁定——**超时 = 3 次**（P09/T01/T02）、F 主指标 = `F(2000)` 0.72 / P50 1342 / P95 2168（F-diag 独立成行、不进 gate）、`channel-top1-seat` **保留默认 true、本次不改码**。

> **构建**：同一冻结构建 `e.jar`（SHA256 `29C72D621A7C0F9F4CFACC837C53B84C9700F914CFC7D16F77A9D51E5A1C0217`），含 **S10（512 句边界截断 / 4000 预算 / 2000 超时 / channel-top1-seat=true）** 与 **S8 在途代码（V8 迁移 + qa_trace 埋点 + eval 接口）**。
> **环境**：DB 副本 `spring_ai_rag_agent_manage_eval_codex`（mysqldump 原始字节恢复，645 分块，内容 UTF-8 完好）；Milvus 集合 `kb_chunks` / `kb_chunks_v2` **只读**（各 645 行，未 rebuild / 未 drop）；rerank sidecar 8010（bge-reranker-base CPU / 12 线程）。
> **口径**：同一脚本 `tools/eval/run_baseline.py`，30 题（25 答案 + 5 no_answer），只传 `question`，topN/threshold 取库内配置；每题命中判定 = 期望 span 出现在 top5 命中 content 中；**1 题 = 4pp**。
> **预热**：各臂为**独立 JVM 冷启动**，本轮**未单独跑 3 题预热**（v1 已验证预热不影响 30 题结果）。每臂第 1 题（D01）含冷路径成本：A 523ms / E 439ms / F 2302ms —— A 臂的 `max` 与 F 臂 D01 的慢路径均源于此，不影响 P50/P95 中位口径（D01 虽 2302ms > 2000ms，但 rerank 实际成功，**不计入超时**）。原计划的 F 臂"预热后复跑"因 **Milvus 19530 停止监听（Docker 引擎未运行）** 未能执行，故 F 的熔断题号只作单次观测，未做稳定性复核（见结论 3 脚注）。
> **真 LLM**：0 次（query-rewrite 未开启）。

## 总判定

**G1（hybrid）未达 gate（0.72 < 0.74，差 1 题）；G2（rerank）质量达标但延迟不达标（P95 2.17s ≫ 800–1000ms）。**
**S10 的三项修复中，截断/预算是真收益（rerank 质量 0.52→0.72、nDCG 0.354→0.544）；保席位规则在本 30 题集上 Recall@5 零增益（18/25，不翻正也不打翻），只带来排序微升（nDCG 0.4655→0.4895、MRR 0.384→0.414）。**

> **两条必报口径**
> 1. **`rerank=enabled` ≠ `rerank 生效`**：熔断期间静默退化为原序，接口仍报告 enabled。本轮 F 臂 **3 次超时触发熔断 60s，其后 14/30 题静默退原序**（3 次超时 = P09/T01/T02；静默退原序 = 这 3 题 + 后续 11 题，即 9 道答案题 + 5 道 NA）。**这 14 题的结果等价于 A 臂**——这是 S9 RV-008 的真实数据复现。
> 2. **`hybrid + rerank` 组合禁用**：C′ 0.60 < E 0.72（本轮），叠加 S1 的 0.68，**两次独立证据**。结论是"两者不要同时开"，**不是**"rerank 无效"——F\*（纯 vector + rerank）的 nDCG 0.5441 是全五臂最高。

## 四臂一览

| 臂 | 配置 | R@5 | MRR@5 | nDCG@5 | direct | para | table | multi_doc | P50 | P95 | max |
|---|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| **A** 控制 | vector, rerank off | **0.64** | 0.391 | 0.4533 | 0.875 | 0.667 | 0.25 | 0.50 | 54 | 81 | 523 |
| **E** | hybrid, rerank off, w=1.0, **seat=true** | **0.72** | 0.414 | 0.4895 | 0.875 | 0.556 | **1.00** | 0.50 | 56 | **73** | 439 |
| **F** | vector, rerank on, 512/4000/**2000** | **0.72** | 0.477 | 0.5391 | **1.000** | 0.778 | 0.25 | 0.50 | **1342** | **2168** | 2302 |
| **C′** | hybrid, rerank on, w=1.0, seat=true, 512/4000/2000 | **0.60** | 0.353 | 0.4144 | 0.875 | 0.444 | 0.50 | 0.50 | 1882 | 2156 | 2182 |

**纯 rerank 质量参照（独立一行，不进入 gate）**

| 臂 | 配置 | R@5 | MRR@5 | nDCG@5 | direct | para | table | multi_doc | P50 | P95 | max |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| **F-diag（F\*）** | vector, rerank on, 512/4000/**8000**（强制不熔断） | **0.72** | 0.485 | **0.5441** | **1.000** | 0.667 | 0.50 | 0.50 | 1470 | 2122 | 2728 |

> F 与 F-diag 回答的是两个不同问题：**F（2000ms）＝按当前配置部署会得到什么**（含熔断污染，运维/产品决策用这条）；**F-diag（8000ms）＝rerank 本身能到什么水平**（25/25 全部真正 rerank，是"纯质量"上界）。F-diag 不进入 gate。**F 主指标口径已定稿**：主表 F(2000)=0.72 / P50 1342 / P95 2168 为 gate 与运维口径；F-diag(8000)=0.72 / nDCG 0.5441 仅作纯质量参照。

> 延迟脚注：`max` 列在 A/E/F 三臂都由**第 1 题 D01**贡献（冷 JVM 首次检索，523 / 439 / 2302ms），故 P50/P95 用 n=30 分位数口径、不受单题毛刺主导。E 的 P95（73ms）低于 A（81ms）是**逐题分布差异**而非 hybrid 更快：剔除 D01 后 A 的慢题是 P07 84ms / D04 77ms，E 的最慢也只有 D06 74ms；P95 恰恰落在 A 的这两个点上。两臂 P50 只差 1–2ms（54 vs 56），**hybrid 与 vector 的耗时差异可忽略**。

## 逐题矩阵
| 题 | 类 | A | E | F(2s) | F\*(8s) | C′ |
|---|---|:--:|:--:|:--:|:--:|:--:|
| D01 | direct | ✓ | ✓ | ✓ | ✓ | ✓ |
| D02 | direct | ✓ | ✓ | ✓ | ✓ | ✓ |
| D03 | direct | ✓ | ✓ | ✓ | ✓ | ✓ |
| D04 | direct | ✓ | ✓ | ✓ | ✓ | ✓ |
| D05 | direct | ✓ | ✓ | ✓ | ✓ | ✓ |
| D06 | direct | ✗ | ✗ | ✓ | ✓ | ✗ |
| D07 | direct | ✓ | ✓ | ✓ | ✓ | ✓ |
| D08 | direct | ✓ | ✓ | ✓ | ✓ | ✓ |
| P01 | paraphrase | ✓ | ✓ | ✓ | ✓ | ✓ |
| P02 | paraphrase | ✓ | ✗ | ✓ | ✓ | ✗ |
| P03 | paraphrase | ✗ | ✗ | ✗ | ✗ | ✗ |
| P04 | paraphrase | ✓ | ✓ | ✓ | ✓ | ✓ |
| P05 | paraphrase | ✓ | ✓ | ✓ | ✓ | ✓ |
| P06 | paraphrase | ✓ | ✓ | ✓ | ✓ | ✓ |
| P07 | paraphrase | ✗ | ✗ | ✓ | ✓ | ✗ |
| P08 | paraphrase | ✗ | ✗ | ✗ | ✗ | ✗ |
| P09 | paraphrase | ✓ | ✓ | ✓ | ✗ | ✗ |
| T01 | table | ✓ | ✓ | ✓ | ✓ | ✓ |
| T02 | table | ✗ | ✓ | ✗ | ✓ | ✓ |
| T03 | table | ✗ | ✓ | ✗ | ✗ | ✗ |
| T04 | table | ✗ | ✓ | ✗ | ✗ | ✗ |
| M01 | multi_doc | ✗ | ✗ | ✗ | ✗ | ✗ |
| M02 | multi_doc | ✗ | ✗ | ✗ | ✗ | ✗ |
| MKB-01 | multi_doc | ✓ | ✓ | ✓ | ✓ | ✓ |
| MKB-02 | multi_doc | ✓ | ✓ | ✓ | ✓ | ✓ |
| NA-01 | no_answer | ✗ | ✗ | ✗ | ✗ | ✗ |
| NA-02 | no_answer | ✗ | ✗ | ✗ | ✗ | ✗ |
| NA-03 | no_answer | ✗ | ✗ | ✗ | ✗ | ✗ |
| NA-04 | no_answer | ✗ | ✗ | ✗ | ✗ | ✗ |
| NA-05 | no_answer | ✗ | ✗ | ✗ | ✗ | ✗ |

## 六个关键结论

### 1. 臂 E：**0.72，不是 0.76；保席位是等权下的无害补丁，30 题集实测零 Recall 收益**
- E 与 v1 的 `w=1.0` 臂（`joint-hybrid-w1.json`）**`passed` 30/30 全同、Recall@5 同为 0.72**。按"翻正/打翻"口径是**零收益**；但**不是逐字节相同**：4 题 `first_hit_rank` 变了（D05 4→1、T02 4→2、T04 4→2、MKB-01 1→2），另有 4 题仅顺序变化（D06/D08/P08/M02）→ nDCG **0.4655→0.4895**、MRR **0.384→0.414**。
  > 口径说明：lead 采用"30/30 pass+rank 全同 = 零收益"，我按该口径落稿。若看 nDCG/MRR，则有微升（+0.024/+0.030）——两句话不矛盾，差别在于"看题级命中"还是"看名次质量"。**无论哪种口径，都不支持"救回 P02 / 0.76"。**
- **P02 仍未进 top5**。落盘中 dense#1 与 bm25#1 是**同一个 chunk**（`…021`，融合分 `2/61`）且已在 #1；#2 也是两路各自 #2（`2/62`）。席位规则插入的两个 id 原本就在前 2 → 空操作。
- P02 的真实缺口是**同一路内相邻名次差**：期望 chunk 是 dense#5（`1/65=0.01538`），被 bm25#3（`1/63=0.01587`）压过。要救回需 `dense-weight > 65/63 ≈ 1.032`，属**单点调权**，lead 已明确不批。
- 完整算术见 `docs/eval/p02-seat-arithmetic.md`。

> **定稿决策（lead 裁决）：`channel-top1-seat` 保留默认 `true`，本次不改代码。**
> - **它不是"救回 P02"的手段**：30 题集实测 **Recall 零增益**（18/25 不变）、**nDCG +0.024、MRR +0.030**；P02 无论开关都救不回（需 `dense-weight > 1.032`，属单点调权，lead 不批）。
> - **保留它的理由**：它是**等权（dense:bm25 = 1:1）下的无害安全带**——常驻兜底，防止将来再调权重时出现「`sparse.get(0)` 绕过 threshold、把低相似 BM25 噪声顶到第 2 位」这类放大（见 S9 RV-011）。**S2 的 `w=0.7:1` 已实测证明降权会放大这个噪声**，届时这条规则是唯一的显式阻断点。
> - **如实记录风险**：`sparse` 侧**不受 `threshold` 约束**（`search()` 只过滤 dense），因此该规则在等权下无害、**降权时会放大噪声**。**若将来要动权重，必须先补 `fusedScore >= 1/(k+topN)` 软门槛**，否则应同时关闭该开关。
> - 关闭路径已验：`seatTop1=false` 等价旧实现（4/5 参重载同一代码路径），回退成本为零。

### 2. 臂 E 的 table = 1.00 保住了（gate 2 PASS）
T02/T03/T04 三道表格题全部翻正（A 臂只有 T01）。这与 v1 的 S4 一致，说明 S10 改动**没有破坏 BM25 表格命中**。

### 3. 臂 F：截断修复效果显著，但本机 CPU 延迟超预算一倍以上
- 质量：F\* 的 nDCG **0.5441** 与 v1 的 S3 臂**完全一致**（0.5441），direct **1.000（8/8 全中）**。→ **512 + 句边界把 C 臂的 0.52 救回到 0.72，nDCG 0.354→0.544**，这是 S10 最硬的收益。
- 延迟：**P50 1342–1470ms / P95 2122–2168ms**，与 v1 S3（1381/2065）持平。S10 把超时从 900 提到 2000，**仍不足以覆盖 P95**。
- **重要副作用（建议列入默认配置前置条件）**：2000ms 下 **P09 / T01 / T02 三题直接超时降级**（日志中 3 次 `request timed out`，`rerankedCount=0`），随后**熔断 60s**，其余 **11 题（T03/T04/M01/M02/MKB-01/MKB-02 + 5 道 NA）全部跳过 rerank**。也就是说 **F 臂 25 道答案题里只有 16 道真正 rerank 过**（json 中 9 道答案题无 `rerankScore`，已逐题核对），0.72 里有相当一部分是"退回 A 臂"的结果。
  > 计数口径：**超时 = 3 次（P09/T01/T02）**。D01（2302ms）/ D06（2077ms）墙钟虽 >2000ms，但 5 条命中均带 `rerankScore`，rerank 实际成功，**不计入超时**。
  > 脚注：本轮 F 为冷启动单次运行（未预热复跑，Milvus 已停），超时集中在前 19 题；若你的环境首题更慢，实际跳过的题号会整体后移。**F\* 臂（8000ms 不熔断）25/25 全部 rerank**，可作为"无污染"对照。
  这正是 S9 的 RV-008（固定 60s 冷却、无半开探测）在真实数据上的复现：**熔断后接口仍标 rerank=enabled，但实际静默退回原序**。

### 4. 臂 C′：rerank 接在 hybrid 上仍然净伤（0.72→0.60）
受熔断影响更严重：**12 题无 rerankScore = 7 道答案题（D06/P01/P02/M01/M02/MKB-01/MKB-02）+ 5 道 NA**，其中 **P01 是靠原序 rank5 才勉强命中**。真正送检过的 paraphrase 题（P03/P07/P08/P09）**4 题全判负**，所以 C′ 的 para 0.444 里只有 P04/P05/P06 是"rerank 后仍对"。**结合 S1（0.68）/ S3（0.72）/ F\*（0.72）看：rerank 的质量增益是真实的，但它被 RRF 融合损害——融合把 BM25 单侧命中排到后面，rerank 拿到的候选池已经失真。** 这与 v1 的结论一致，且在 512 截断下**复现**。

### 5. 臂 A：环境零漂移（gate 6 PASS）
A 臂 30/30 与 `baseline-vector-v1.json` 的 `passed` + `first_hit_rank` **逐题完全一致**，R@5 = 0.64 复现。
延迟 54/81ms vs 历史 46/127ms（历史取 `joint-vector.json` 的 46/127；`baseline-vector-v1.json` 的 46.5/82.5 单题毛刺 3679ms）：P50 **+8ms**（含 qa_trace 异步写入，符合 S8 预估 2–5ms 量级的上限），P95 **更低**。**差值 < 10ms，不构成环境漂移**。
> **待办（不进本次 gate）**：S8 定稿后需复测一次 A 臂延迟，确认 trace 写入开销在正式实现下仍 < 10ms。

### 6. 拒答率：五臂全为 0.0（口径单列，不进 gate）
5 道 no_answer **全部返回了 hits**。这是**结构性**的：hybrid 模式下 BM25 通道必然返回 topN，`零命中才算拒答` 的口径在 BM25 参与时不可能成立。vector 臂（A/F）同样 0.0，说明这不是 hybrid 独有。
**后续建议（不进 gate）**：rerank 的**强负分**（如 < -5）可作为"无关"信号用于拒答；v1 的 D05 实测有 `-0.227 vs +2.176` 的区分度，值得单独做一条实验。

## gate 逐条（v1 口径沿用，主判据 = E）

| # | 判据 | 结果 | 证据 |
|---|---|---|---|
| 1 | E Recall@5 ≥ 0.74（vs A 0.64，+10pp） | **FAIL** | 0.72（18/25），需 19/25；差 1 题（P02） |
| 2 | E table = 1.00 不掉 | **PASS** | 1.000（4/4：T01–T04 全中） |
| 3 | F ≥ 0.72 且 nDCG 仍最高 | **PASS** | 0.72；nDCG 0.5391（F）/ 0.5441（F\*）均为全场最高（修正口径下仍成立） |
| 4 | F P95 增量 ≤ 800–1000ms | **FAIL** | P95 2168ms（vs A 81ms，**+2087ms**）；3 次超时（P09/T01/T02）触发熔断 60s，其后累计 **14/30 题未 rerank** |
| 5 | C′ ≤ E（rerank 不救 hybrid） | **PASS** | 0.60 < 0.72；para 0.444 < 0.556 |
| 6 | A 30/30 与历史一致（环境无漂移） | **PASS** | 逐题 `passed`+`first_hit_rank` 全同 |

**4 PASS / 2 FAIL。** 与 v1 的 3/2 相比，新增 PASS 的是「F 质量达标」（截断修复的功劳），新增 FAIL 的是「F 延迟」（不变）。

## 与 v1（`joint-g1g2-v1.md`）的差异

| 项 | v1 | v2（S10 后） | 变化 |
|---|---|---|---|
| hybrid 最优（w1, rerank off） | 0.72 / table 1.00 / nDCG 0.4655 | **0.72 / table 1.00 / nDCG 0.4895** | Recall 不变；**nDCG +0.024、MRR +0.030**（席位改善名次，未翻正题） |
| vector + rerank 质量 | 0.72 / nDCG 0.5441（512/4000/2000 扫参） | **0.72 / nDCG 0.5441**（同配置） | **无变化**（S1 已是修复后的值） |
| vector + rerank 延迟 | P50 1381 / P95 2065 | **P50 1342 / P95 2168** | 持平 |
| hybrid + rerank | 0.68（S1） | **0.60** | **更差**（本次 2000ms 熔断更早触发） |
| 默认值 | max-doc 160 / budget 1600 / timeout 900 | **512 / 4000 / 2000** | S10 已改，但 vector 默认路径仍 `rerank=false`，**线上行为不变** |

> ⚠️ 注意：v1 的 S1/S3 扫参轮本来就用了 512/4000/2000，所以「截断修复的收益」在 v1 里已经量化过（0.52→0.68 / 0.72）。**v2 的价值不在于"又发现一次收益"，而在于确认：在 S10 落地为默认值后，这些收益稳定复现，且保席位规则没有带来任何额外收益。**

## 指标口径修正记录（2026-12-17）

**缺陷**：旧 nDCG@5 对 top5 中每个「含任一 expected span」的 rank 都加 `1/log2(rank+1)`。当切分重叠导致同一 span 出现在多条 chunk（如 MKB-01 有 5 条 chunk 都含同一 span）时，DCG 被重复累加而 IDCG 固定为 1 → **单题 nDCG 可 > 1**（实测 MKB-01 最高 2.9485）。

**修正**（Java `EvalMetrics.scoreCase` 与 `tools/eval/run_baseline.py` 已同步；`tools/eval/recompute_ndcg.py` 对 `docs/eval/*.json` 全量就地重算）：

```
DCG  = Σ_rank (该 rank 首次命中的 span 个数) / log2(rank + 1)     # rank 从 1 起
IDCG = Σ_{j=1..min(|spans|, 5)} 1 / log2(j + 1)                    # match_mode=all
IDCG = 1 / log2(2) = 1                                             # match_mode=any
nDCG = min(DCG / IDCG, 1.0)                                        # 单题必 ≤ 1
```

单 span 且只命中一次时与旧口径**完全等价**（历史基线仍可比）；只有重复计分被去掉。Recall@5 / MRR@5 / 拒答率不使用 DCG，**数值不变**，gate 结论不变。

**影响（同批落盘数据重算）**：

| 臂 | 旧 nDCG@5 | 修正后 | 受影响题（旧值） |
|---|---:|---:|---|
| A vector | 0.4860 | **0.4533** | MKB-01（1.3175） |
| E hybrid+seat | 0.5250 | **0.4895** | MKB-01（1.5178） |
| F vector+rerank(2000) | 0.6371 | **0.5391** | D02/D04/D07（1.50/1.50/1.6309）、MKB-01（1.3175） |
| F\\* vector+rerank(8000) | 0.6873 | **0.5441** | 同上 + MKB-01（2.9485） |
| C′ hybrid+rerank | 0.4871 | **0.4144** | D02（1.50）、MKB-01（1.9485） |

修正后 F\\* 0.5441 > F 0.5391 > E 0.4895 > A 0.4533 > C′ 0.4144——**结论方向不变**（F 系仍最高、hybrid+rerank 仍最差），但 F\\* 对 A 的 nDCG 优势由 +0.201 收窄到 **+0.091**。`baseline-vector-v1.md`、`hybrid-v1.md`、`joint-g1g2-v1.md`（脚注）与全部 `docs/eval/*.json` 已同步。

## 复现命令

```powershell
# 1) 取冻结构建
mvn -o -q -pl spring-ai-rag-agent-manage-admin -am compile
mvn -o -q -pl spring-ai-rag-agent-manage-admin -am "-Dmaven.test.skip=true" package
# e.jar = spring-ai-rag-agent-manage-admin/target/*.jar，SHA256 见文首

# 2) DB 副本（不碰 live 库）
$bin='D:\DevTools\mysql-8.0.46-winx64\bin'
cmd /c "`"$bin\mysqldump.exe`" -uroot -proot --default-character-set=utf8mb4 --single-transaction spring_ai_rag_agent_manage > %TEMP%\evalcodex.sql"
cmd /c "`"$bin\mysql.exe`" -uroot -proot -e `"DROP DATABASE IF EXISTS spring_ai_rag_agent_manage_eval_codex; CREATE DATABASE spring_ai_rag_agent_manage_eval_codex CHARACTER SET utf8mb4;`""
cmd /c "`"$bin\mysql.exe`" -uroot -proot --default-character-set=utf8mb4 spring_ai_rag_agent_manage_eval_codex < %TEMP%\evalcodex.sql"

# 3) 每臂启动（--app.auth.captcha.enabled=false 是评测必需，否则登录被验证码拦截）
java -jar %TEMP%\e.jar --spring.profiles.active=local `
  "--spring.datasource.url=jdbc:mysql://localhost:3306/spring_ai_rag_agent_manage_eval_codex?useUnicode=true&characterEncoding=utf8&serverTimezone=Asia/Shanghai" `
  --server.port=8089 --app.auth.captcha.enabled=false `
  --app.retrieval.mode=<vector|hybrid> --app.retrieval.rerank.enabled=<true|false> `
  [--app.retrieval.rerank.timeout-ms=2000] [--app.retrieval.dense-weight=1.0] [--app.retrieval.channel-top1-seat=true]

# 4) 跑评测
python tools/eval/run_baseline.py --base-url http://localhost:8089 `
  --out docs/eval/<name>.json --system "<label>" --mode <vector|hybrid> --collection <kb_chunks|kb_chunks_v2>
```

## 遗留 / 下一步建议（≤3）

1. **保席位规则：已定稿保留默认 `true`（本次不改）**——定位为"等权下的无害安全带"，Recall 零增益（仅 nDCG/MRR +0.024/0.03）。**前置条件**：未来若调 `dense-weight`（< 1.0 或 > 1.0），须先补 `fusedScore >= 1/(k+topN)` 软门槛，因为 `sparse` 路不受 threshold 约束、降权会放大噪声（S2 的 0.7:1 已实测，见 S9 RV-011）。
2. **rerank 若要做可选默认，必须先解决延迟**：本机 CPU P50 1.4s 是硬下限。可选方向：GPU、更小模型、或把 `max-candidates` 从 32 降到 10（需重新验质量），否则 2000ms 超时 + 60s 熔断会持续制造"假生效"。
3. **拒答能力**（0.0）建议单独立项：用 rerank 强负分做信号，或对 hybrid 的 BM25 路加相似度门槛。当前 5/5 全误报，是 v2 相比 v1 未改善的唯一质量维度。

## 制品

| 文件 | 内容 |
|---|---|
| `docs/eval/joint-v2-vector.json` | 臂 A（控制）30 题 |
| `docs/eval/joint-v2-hybrid-seat.json` | 臂 E（hybrid + seat）30 题 |
| `docs/eval/joint-v2-vector-rerank-s10.json` | 臂 F（vector + rerank，2000ms）30 题 |
| `docs/eval/joint-v2-vector-rerank-nocircuit.json` | 臂 F\*（诊断，8000ms 不熔断）30 题 |
| `docs/eval/joint-v2-hybrid-rerank-s10.json` | 臂 C′（hybrid + rerank + seat，2000ms）30 题 |
| `docs/eval/p02-seat-arithmetic.md` | P02 算术核对（保席位为何救不回） |
## 附录 A：S10 改动静态核查（不跑服务，读码 + 已有单测）

### A1. `channel-top1-seat` 是否只影响 hybrid？关闭时是否等价旧行为？
- **只在 hybrid 生效**：唯一调用点是 `RecallService.java:120-123` 的 `if (mode == HYBRID)` 分支；`vector` 走 `vectorStore.similaritySearch`，**完全不经过 `fuse()`** → `mode=vector` 时该开关**零影响**（本机 A 臂 0.64/30 题不变可佐证）。
- **关闭时**：`fuse(..., seatTop1=false)` 直接 `return truncated`，与 4/5 参重载的旧实现**同一份代码路径**（旧重载就是 `fuse(..., 1.0, 1.0, false)`）。
- **单测覆盖**：`HybridRetrievalServiceTest.channelTop1SeatPutsEachPathTopHitInFirstTwoSlots` 断言了 `noSeat.get(0)==5`（共现项在前，即旧序）与长度 5；**但没有逐元素 golden 断言**「关闭 == 旧实现全序列」。→ **部分覆盖**，建议补一条 `assertThat(fuse(a,b,5,k)).isEqualTo(fuse(a,b,5,k,1.0,1.0,false))` 的逐元素等价用例（S11 可顺手加）。

### A2. 保席位在边界下会不会产生重复或长度异常？
- **重复**：`fused` 是 `Map<Long,Double>`，`out` 内 id 天然唯一；`seatIds` 用 `contains` 去重；填充时 `if (!seatIds.contains(id))` 跳过 → **不会重复**（`channelTop1SeatDeduplicatesWhenBothPathsShareTopHit` 已验）。
- **长度**：
  - `out.size() >= topN` 时：`seated` 至少含 `truncated`（topN 条），最终截断到 topN → **恰好 topN**。
  - `out.size() < topN` 时：**返回 `out.size()` 条（不填充）** —— 与旧实现一致，不是缺陷（候选本来就不足）。
  - `topN = 1` 且两路 top1 不同：`seated` 先放 dense#1 再放 bm25#1，截到 1 条 → **BM25 席位被丢弃**（`subList(0, topN)`，第 200-202 行）。语义上是「dense 优先」，可接受但建议注释写明。
  - `topN = 2` 且两路 top1 不同：两席刚好占满，**共现项被完全挤出** —— 这是规则的预期行为，但对 no_answer 类是"把 BM25 噪声提到第 2 位"（见 S9 RV-011）。
- **一个真实的小语义问题**：`sparse.get(0)` 不受 `threshold` 过滤（`search()` 只过滤 dense，见 `HybridRetrievalService.java:78`）。等权下无害（它本来就在 top5），但降权时会把低相似 BM25 命中顶到第 2 位。见 S9 RV-011。

### A3. 句边界截断：超长首句 / 空串 / 超短段
- `truncateAtSentence`（`HttpRerankClient.java:85-101`）：
  - `text.length() <= maxChars` → **原样返回**（不补空格、不加省略号）→ P09 那种 131 字符段落**原封不动**送出。
  - `null` → `""`。
  - 首句本身超 `maxChars`（窗口内找不到任何句末标点）→ `cut=-1` → `substring(0, maxChars)` **硬截断**，不会返回空串。
  - 句末标点集合：中文 `。！？；` + 英文 `.!?;` + `\n`（`treatsNewlineAndEnglishPunctuationAsBoundaries` 已验证）。
- 单测 6 条全绿（`RerankTruncationTest`），含 `preservesAnswerSpanBeyondOld160Limit`（D05 span 在 140 字后的模拟）。

### A4. `char-budget=4000` + `max-doc-chars=512` 最多送几段？延迟预判？
- 预算循环（`RecallService.java:200-209`）：`len = min(text.length, 512)`，`k` 从 0 起，`budget+len > 4000` 时 break（仅 `k>0` 生效）。
  → **满 512 字的长段最多送 7 段**（7×512=3584；第 8 段 4096>4000 被截）。
  → 短段则按实际长度累加，段数更多（例如 200 字/段 → 20 段，但受 `max-candidates=32` 与 `surviving.size()` 约束）。
- **实测（本机）**：F 臂 P50 **1342ms** / P95 **2168ms**，与 v1 S3（1381/2065）**基本一致**。
- **预判修正**：我在 S5 里给的是「P50 1.4–1.6s」，**实测吻合**；但**2000ms 超时对 P95 不够**（2168 > 2000），会稳定产生 3 次连续超时 → 60s 熔断（见正文结论 3）。

### A5. 静态核查额外发现（1 条，非阻塞）
`HybridRetrievalService.fuse` 里 `byId.putIfAbsent` 遍历 `out`（全量），而 `seated` 遍历 `truncated`（topN）——当 `out.size() > topN` 且某一席位 id 恰好落在 `(topN, ...]` 之间时，`byId` 能取到它（**正确**）。但若将来有人把 `byId` 改成只遍历 `truncated`，席位逻辑会静默失效。建议加一行注释说明"必须用全量 out 建索引"。
