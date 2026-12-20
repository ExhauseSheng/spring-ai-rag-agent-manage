# P1.1-S5 联合质量验证（G1 hybrid + G2 rerank）—— 四臂 + 有界参数扫

> 同一冻结构建（S7 源码，含 G3 query-rewrite 但默认关闭）：首轮 A–D 用 s5.jar（SHA256 13E63E7D…7154），扫参轮 S1–S4 用 s5b.jar（SHA256 46CBD8AA…5CD7）。同一 DB（document_chunk=645，kb_chunks_v2=645）、同一脚本、同一口径（30 题，仅传 question，topN/threshold 取库内配置）。每配置先 3 题预热。**真 LLM 调用 0**（query-rewrite 未开启）。
> **稳定性桥接**：新 jar 上复跑 w1 配置（S4）得 0.72，与 S5 首轮 `joint-hybrid-w1.json` 逐项一致（R/M/N 全同，p50 52.5→53.5ms）→ 换 jar 未改变行为，下文数字可横向比较。
> **样本噪声**：30 题中 25 道答案题，**1 题 = 4pp**。任何 ±1 题的差异不应被解读为配置优劣。
> **nDCG 口径修正（P1.1-S17，后于本文）**：本文所有 nDCG 数值为**旧口径**（同一 span 重复出现在多个 rank 时会重复计分，单题可 >1），仅作历史快照；修正值与影响见 `joint-g1g2-v2.md`「指标口径修正记录」。Recall/MRR/拒答率不受影响。

## 总判定：**G1/G2 未达 gate；建议保留为 config-gated，不作为默认能力**

主判据（hybrid 最优配置 = **w1 / S4，rerank 关闭**）为 **0.72**（18/25），**未达 0.74（+10pp）也未达 0.85**；0.74 需 19/25，**差 1 题**。
5 条 gate 中 **3 PASS（table 1.00 / P95 无增量 / 熔断降级）/ 2 FAIL（Recall +8pp / paraphrase 0.556）**。
**但本轮同时挖出了一条反向结论：回暖后的 rerank 接在「纯向量」上能把 0.64 拉到 0.72（+8pp，nDCG 0.687 全场最高），真正的负收益来自 BM25 融合与 dense 权重的冲突。** 详见「四个问题的答案 / S3」。


## 全部配置一览

| 配置 | mode | rerank | 权重 | rerank 预算/截断/超时 | Recall@5 | MRR@5 | nDCG@5 | direct | para | table | P50 | P95 |
|---|---|---|---|---:|---|---:|---:|---:|---:|---:|---:|---:|---:|
| **A 基线** | vector | off | – | – | **0.64** | 0.3913 | 0.486 | 0.875 | 0.667 | 0.250 | 46 | 127 |
| B | hybrid | off | 2:1 | – | 0.64 | 0.3680 | 0.475 | 0.875 | 0.667 | 0.250 | 52 | 114 |
| C | hybrid | on | 2:1 | 1600/160/900 | **0.52** | 0.2980 | 0.452 | 0.625 | 0.556 | 0.250 | 782 | 950 |
| D | hybrid | on(熔断) | 2:1 | – | 0.64 | 0.3680 | 0.475 | 0.875 | 0.667 | 0.250 | 48 | **72** |
| **S4 = w1** | hybrid | off | 1:1 | – | **0.72** | 0.3840 | 0.506 | 0.875 | 0.556 | **1.000** | 54 | 94 |
| S1 | hybrid | on | 1:1 | 4000/512/2000 | **0.68** | 0.4647 | 0.617 | **1.000** | 0.556 | 0.500 | 1588 | 2180 |
| S2 | hybrid | off | 0.7:1 | – | **0.48** | 0.3433 | 0.455 | **0.500** | 0.222 | **1.000** | 60 | 91 |
| S3 | **vector** | on | – | 4000/512/2000 | **0.72** | 0.4847 | **0.687** | **1.000** | 0.667 | 0.500 | 1381 | 2065 |

（A/B/C/D 来自 `joint-*.json`；S1–S4 来自 `sweep-s*.json`。）

## 四个问题的答案

### S1「是否只是 160 字截断害了 rerank？」→ **部分是，但仍不够**
放大到 512 字 / 4000 预算 / 2000ms 后，C 的 0.52 回到 **0.68**（+16pp），**direct 0.625→1.000**（8/8 全中），nDCG 0.452→0.617。→ 截断确实是最主要的质量杀手，**该修复必须做**。
但 table 只到 0.50（T03/T04 仍失），paraphrase 仍 0.556，**总召回 0.68 仍差 2 题**才到 0.74。原因：T03/T04 的答案在 S4 里是 **BM25 单侧命中**（top5 里唯一的 `bm25` 来源），开 rerank 后**该命中直接从 top5 消失**（S1 的 T03/T04 top5 全是 `hybrid`，已无 bm25 来源）——仅凭落盘 top5 无法区分「该 chunk 未进入送检池」与「送检后被 rerank 排出」；但两种情况指向同一工程结论：**BM25 单侧命中在 rerank 路径上没有任何保护席位**。建议下一轮加候选池日志（送检 chunkId 列表）定位到底是哪一层丢的。

### S2「table 胜利是否来自 BM25 主导、dense 加权是元凶？」→ **是，但反向加权过头**
`w_dense=0.7` 时 **table 1.000（4/4 全中）**，证明表格题靠 BM25 精确匹配。但代价惨重：**direct 0.875→0.500**（D03/D05/D08 掉，D06 在 A 臂本就未中）、para 0.667→0.222、**总召回 0.48**。
→ dense 加权确实是 table 的元凶（2:1 压掉、1:1 兼顾、0.7:1 过头）。**w=1.0 是当前唯一能同时保住 table 1.00 和 direct 0.875 的点**（S4）。

### S3「rerank 模型/口径本身是否不适配本数据？」→ **否——恰恰相反，这是本轮最关键的反证**
**纯向量 + rerank（不开 hybrid）= 0.72**，**高于** hybrid+rerank（0.68）和 hybrid 无 rerank（0.72 同分）。且 nDCG **0.687（全场最高）**、direct **1.000**。
而向量基线 A 是 0.64 → **rerank 对纯向量是 +8pp 的正收益**：逐题为 **3 升 1 降** —— D06 / P07 / T02 由不中转中，P09 掉了。

关于唯一那处损失 P09（必须说清，避免拿它当截断的借口）：它的期望 chunk `2133426902925914119` 全文只有 **131 字符**，答案 span 在第 50 字符——**160 字截断也砍不到它**。也就是说 P09 掉是 rerank 模型的真实误判，与截断无关。这让 +8pp 的结论更干净：**质量净增不是靠免于截断的运气，而是 rerank 本身的增益超过了它引入的 1 处误伤。**
（复现：`joint-vector.json` / `sweep-s3.json` 的 `results[P09].hits`。）
→ **rerank 不是负收益，BM25 融合才是**。在 hybrid 里，rerank 拿到的候选已被 RRF 的共现偏差改写（T03/T04 的 BM25 单侧命中在融合排序里靠后），所以 hybrid+rerank 反而低于 vector+rerank。
→ 这条推翻了「G2 靠 rerank 救 G1」的前提：**rerank 单独作用时是好的**。

### S4 → **稳定**：0.72 / table 1.00 / p95 94ms，与首轮 w1 完全一致（未受新 jar 影响）。

## gate 逐条（主判据 = **hybrid 最优配置** = w1 / S4，rerank off）

> 口径说明：任务原文是「C 类主判据看 hybrid + 最优配置」。混合检索能达到的最好结果是 **w1、rerank 关闭 = 0.72（S4）**，不是 S1（0.68）——因为开启 rerank 会反而把质量拉低。因此下表主栏用 S4，右栏并列 S1 作参照，避免把「开了 rerank 的较差结果」当成 G1 的上限。

| # | 判据 | 主判据（S4 = hybrid w1, rerank off） | 参照（S1 = hybrid w1 + rerank） |
|---|---|---|---|
| 1 | Recall@5 ≥0.74 或 ≥0.85 | **FAIL** — 0.72（18/25），需 19/25（0.76），**差 1 题** | FAIL — 0.68（17/25），差 2 题 |
| 2 | table = 1.00 不掉 | **PASS** — 1.000（4/4） | FAIL — 0.500 |
| 3 | paraphrase ≥0.667 | **FAIL** — 0.556（5/9） | FAIL — 0.556 |
| 4 | P95 增量 ≤800–1000ms | **PASS** — 94ms vs A 127ms（**无增量，反而更快**） | FAIL — +2053ms |
| 5 | 熔断降级 ≈ 无 rerank、不回 690ms | **PASS** — D 与 B 30/30 题 top5 完全一致，P95 **72ms** | — |

**结论：主判据下 3 PASS / 2 FAIL → 仍未过 gate。**
- 差的那一题（0.72 → 0.74）就是 **paraphrase 的 P02**：期望 chunk 2133426858042667014 在 A 臂排第 5，hybrid 里 bm25 的 2133426858109775873 插到第 4，把它挤到第 6。**gate 1 和 gate 3 在这里是同一个失败点**，不是两个独立缺陷。
- 这个判断必须在「30 题 = 1 题 4pp」的前提下读：0.72 与 0.74 的差距在统计上不可区分，**不能声称「接近达标」**，也不能声称「已达标」。

### 如果只看「开了 rerank」的路线
S1（0.68 / +2053ms）与 S3（0.72 / +2065ms）都没有换来正收益，反而在 160 字截断下退到 0.52。**rerank 在 CPU 上的延迟代价（1.4–1.6s P50）与质量收益不成比例**，这是把 rerank 移出默认链路的直接依据。

## 相对 A 臂的逐题 delta（点名）

| 题 | 类 | A | S4(=hybrid 最优) | S1(+rerank) | S3(vector+rerank) | 说明 |
|---|---|---|---|---|---|---|
| **T02** | table | ✗ | **✓** | ✓ | **✓** | 纯 BM25 命中，hybrid 与 rerank 都救回 |
| **T03** | table | ✗ | **✓** | ✗ | ✗ | **只在 rerank 关闭时命中**；开 rerank 后 top5 里再无 bm25 来源 |
| **T04** | table | ✗ | **✓** | ✗ | ✗ | 同 T03 |
| **P02** | para | ✓ | **✗** | ✓ | ✓ | **hybrid 的唯一损点**：期望 chunk …014 在 A 臂排第 5，hybrid 里 bm25 的 …873 插到第 4，把它挤到第 6 |
| **D06** | direct | ✗ | ✗ | **✓** | **✓** | 只有 rerank 能救（两臂都靠 rerank） |
| **P07** | para | ✗ | ✗ | ✗ | **✓** | 仅 vector+rerank 救回 |
| **P09** | para | ✓ | ✓ | ✗ | **✗** | rerank 误判（该 chunk 仅 131 字符，与截断无关） |
| **D05** | direct | ✓ | ✓ | ✓ | ✓ | 截断受害样本：160 字下 rerank −0.227，512 字下 +2.176 |

**读法**：
- **table 的胜利（0.25 → 1.00）完全来自 BM25 且只在 rerank 关闭时存在**。一旦开 rerank，T03/T04 双双丢失。这是「rerank 与 hybrid 不能简单叠加」的硬证据。
- **rerank 的收益（D06/P07/T02）在 vector 上体现得最干净**（S3：3 升 1 降，+8pp），在 hybrid 上被抵消（S1：2 升 1 降，净 −1 题）。
- **P02 是 G1 唯一真正的质量损失**，且它是 1 题——在这个样本量下，它和 gate 的 1 题差距是同一量级。

## 熔断（臂 D）处理说明 —— 前 3 题怎么处理

臂 D 的难点是「熔断要连续 3 次失败才打开」，若直接跑 30 题，前 3 题仍会走深池 + 降级顺序，污染数字。处理方式：

1. sidecar 停止后，先用 **3 次独立 recall-test 调用**（取 3 道预热题，不计入 30 题结果）把熔断顶开——第 3 次失败返回后 `isCircuitOpen()` 转 true；
2. 确认熔断已开（`RecallService` 的 `rerankActive=false`，即走浅池 `topN`）；
3. 再跑正式的 30 题，全部落在熔断窗口内。

**有效性证据**：臂 D 的 30 题 top5 与臂 B（`rerank=false`）**逐题 `(chunkId, score, source)` 三元组完全一致，差异集合为空**。若前 3 题真的走了深池，这里必然出现至少 3 处差异——没有，说明熔断在整个 30 题期间始终打开，数字未被污染。

## 教训（写给自己和后续任务）

1. **30 题集太小，单题 = 4pp**。0.68 / 0.72 / 0.74 三档在这个样本量下彼此不可区分。任何「+2pp 提升」「差 1 题」的结论都不能单独作为产品决策依据——**先扩到 100+ 题，再谈 gate**。
2. **rerank 需要完整段落文本才有意义**。160 字截断把答案 span（D05 在第 138 字符）整段砍掉，rerank 看到的是「不含答案的文本」，于是给出 −0.227 的负分。截断不是「精度损失」，是**让模型判断一个它根本没看到的东西**。
3. **CPU reranker 不划算**。质量回到 0.68–0.72 需要 4000/512 预算，代价是 P50 1.4–1.6s、P95 2.1s。在「质量没过线」的前提下，这个延迟没有换取任何可用收益。
4. **RRF 权重是敏感参数，不能靠单点调参定默认值**。w=2:1 打掉 table，w=0.7:1 打掉 direct，只有 w=1.0 平衡——而 w=1.0 恰好就是「不加权」的默认。这说明**在当前候选生成逻辑下，加权不是正确的调整维度**，需要的是「每路保留席位」或按题型路由。
5. **「G2 rerank 救 G1 hybrid」这个假设被证伪**。rerank 单独作用于干净候选是 +8pp；接在 RRF 之后反而低于不加 rerank。**问题在融合，不在 rerank。**
## 核心归因（三条，互相独立）

1. **BM25 与表格题绑定，但与 dense 题型冲突**。table 的 3 个可救命中全是 BM25 单侧；dense 权重一升（2:1）就全丢，一降（0.7:1）就保住 table 但把 direct 打成 0.500。**单一全局权重无法同时满足两类题**——需要按题型/按 channel 的策略，而不是调一个标量。
2. **rerank 本身有效，但只对干净候选有效**。vector+rerank = 0.72（vs vector 0.64，+8pp，nDCG 全场最高）。一旦前面接 RRF，候选已被共现偏差搅乱，rerank 反而把正确的 BM25 命中重排掉（hybrid+rerank 0.68 < vector+rerank 0.72）。
3. **160 字截断是纯粹的工程缺陷**（必须修）。可复现证据（D05，期望 chunk `2133426858214633475`，答案 span 位于 chunk 内第 **138** 字符）：
   - 160 字截断（臂 C）：该 chunk 的 `rerankScore = **−0.227**`，被压到第 3 位；
   - 512 字（S1）：同一 chunk **+2.176**，升到第 2 位。
   同一 chunk、同一问题，仅截断长度不同就差 **2.40 分**，且**答案 span 从头到尾都在被砍掉的后半段**——rerank 模型看到的是一段根本不含答案的文本。
   （复现：`joint-hybrid-rerank.json` / `sweep-s1.json` 的 `results[D05].hits` 中 `chunkId=2133426858214633475` 的 `rerankScore` 与 `content`。）

## 结论与建议（Lead 裁决，照抄，不改字样）

> 以下 6 条为 Lead 的正式裁决。本轮验证只提供数据与归因，**默认值变更由 Claude 执行，不在本任务范围**。

1. **gate 结果：未通过。** 最优 Recall@5 = 0.72（18/25），需 0.74（19/25）；差 1 题。**如实写明 30 题小样本 ±1 题 = ±4pp，不能声称"接近达标"**。
2. **S7 的修复通过**（gate4）：D 臂 = B 臂同分同序、P95 71.6ms（此前 690ms）→ 深度解耦 + 熔断回落有效，无「sidecar 挂掉净回退」。
3. **rerank 不进默认链路（收益不成立/不划算）**：在纯向量上 rerank 有 +8pp（0.64→0.72，nDCG 0.687 全场最高），但当前 CPU bge-reranker-base 需 4000/512 预算才有效，P50 1.4–1.6s / P95 2.1s，远超 800–1000ms 验收线；160 字截断下更是 **0.52 的净负收益**。→ 默认 `enabled=false`，保留代码与 sidecar，待换更快的 reranker（GPU / 更小模型）再评估默认开启。
   - **160 字截断是必须修的工程缺陷**（D05 证据：同一 chunk 160 字 −0.227 / 512 字 +2.176，答案 span 在第 138 字符）；即使不默认开启，`max-doc-chars` 也不应低于 512，否则 rerank 在错误前提下工作。
4. **加权 RRF 判为无效**：w2:1 把 w1 唯一的胜利（table 0.25→1.00）打没了（B table 0.25）；w0.7 更差（S2 0.48）。→ `dense-weight` 默认改 **1.0**（回到无加权 RRF，即 w1 口径）。
5. **默认检索模式保持 `vector`（不切换到 hybrid）**：hybrid w1 虽有 +8pp 与 table 1.00，但未达 gate，且需要 v2 集合重建 + 上传链路双写 embedding（写放大）；按「未过验收线不改默认」原则，hybrid 作为**一键可开**能力（`APP_RETRIEVAL_MODE=hybrid`）并在 md 里给建议：**若用户要 table 能力，开 hybrid w1（0.72、P95 96.7ms、零延迟代价）**。
6. **改默认值不是你的活**（我已派给 Claude）。你只写文档。

**与本案数据的对应关系（供复核，不改变裁决）**：
- 第 1 条 → 本文「gate 逐条」主判据栏（S4 = 0.72，18/25）。
- 第 2 条 → 「熔断（臂 D）处理说明」+ 补充证据 1（30/30 题三元组全等）。
- 第 3 条 → 「四个问题的答案 / S1」（0.52 → 0.68 的截断证据）+「延迟账」。
- 第 4 条 → 「四个问题的答案 / S2」（table 1.00 只在 rerank 关闭时出现）。
- 第 5 条 → 「总判定」+ 本文建议开 hybrid w1 的适用场景。
- 第 6 条 → 本轮未改任何 src / 配置默认值（`git status` 中 src 改动全部来自 Claude）。
## 逐题判定矩阵（A/B/C/D/S1-S4）

| 题 | 类 | 问题(截断) | A | B | C | D | S1 | S2 | S3 | S4 |
|---|---|---|---|---|---|---|---|---|---|---|
| D01 | direct | 珀金（William Henry Perkin）是哪 | Y | Y | Y | Y | Y | Y | Y | Y |
| D02 | direct | 珀金几岁进入皇家化学学院？ | Y | Y | Y | Y | Y | Y | Y | Y |
| D03 | direct | 世界上第一批合成染色织物是哪一年生产出来的？ | Y | Y | N | Y | Y | N | Y | Y |
| D04 | direct | 是谁最早发现并鼓励珀金的化学天赋？ | Y | Y | Y | Y | Y | Y | Y | Y |
| D05 | direct | SETI 科学家在讨论'人类是否孤独'时，对 UFO | Y | Y | Y | Y | Y | N | Y | Y |
| D06 | direct | SETI 定向搜索使用的世界最大射电望远镜分别位于哪 | N | N | N | N | Y | N | Y | N |
| D07 | direct | 海龟与鲸、儒艮相比，在'回归海洋'这件事上有什么不同 | Y | Y | Y | Y | Y | Y | Y | Y |
| D08 | direct | 新西兰对学龄儿童听力损失的研究持续了多久？结论比例是 | Y | Y | N | Y | Y | N | Y | Y |
| P01 | paraphrase | 1856 年时奎宁（抗疟药）的市场供应出现了什么情况 | Y | Y | Y | Y | Y | N | Y | Y |
| P02 | paraphrase | 珀金在决定投产染料前，向谁征询了商业建议？ | Y | Y | Y | Y | Y | N | Y | N |
| P03 | paraphrase | 珀金发明的合成染料如今在医学上还被用于什么方向？ | N | N | N | N | N | N | N | N |
| P04 | paraphrase | SETI 科学家假设外星生命应当具备怎样的化学基础？ | Y | Y | Y | Y | Y | Y | Y | Y |
| P05 | paraphrase | 按文中估计，平均多少颗恒星中可能有一颗带生命的行星？ | Y | Y | Y | Y | Y | N | Y | Y |
| P06 | paraphrase | 耶鲁大学的两位研究者测量了多少种现存龟类的骨骼？ | Y | Y | Y | Y | Y | Y | Y | Y |
| P07 | paraphrase | 现代陆龟的祖先在演化史上经历了什么？ | N | N | N | N | N | N | Y | N |
| P08 | paraphrase | 反传统思考者（iconoclast）的大脑有什么不同 | N | N | N | N | N | N | N | N |
| P09 | paraphrase | 描述派与规定派的对立被类比成什么政治框架？ | Y | Y | N | Y | N | N | N | Y |
| T01 | table | 《Children with auditory pr | Y | Y | Y | Y | Y | Y | Y | Y |
| T02 | table | 《Venus in transit》第 18 题人物 | N | N | N | N | Y | Y | Y | Y |
| T03 | table | 《A neuroscientist reveals  | N | N | N | N | N | Y | N | Y |
| T04 | table | 《Attitudes to language》第 9 | N | N | N | N | N | Y | N | Y |
| M01 | multi_doc | 剑9 Test 2 的 Passage 2 与 Pa | N | N | N | N | N | N | N | N |
| M02 | multi_doc | SETI 扫描外星信号使用的射电频段是多少？金星凌日 | N | N | N | N | N | N | N | N |
| MKB-01 | multi_doc | 安装步骤的第一步是什么？ | Y | Y | Y | Y | Y | Y | Y | Y |
| MKB-02 | multi_doc | 安装步骤的第一步是什么？ | Y | Y | Y | Y | Y | Y | Y | Y |
| NA-01 | no_answer | 珀金的妻子是谁？ | N | N | N | N | N | N | N | N |
| NA-02 | no_answer | 珀金是否获得过诺贝尔奖？ | N | N | N | N | N | N | N | N |
| NA-03 | no_answer | 深海鮟鱇鱼的天敌是什么？ | N | N | N | N | N | N | N | N |
| NA-04 | no_answer | 剑9 里关于量子计算的讨论主要观点是什么？ | N | N | N | N | N | N | N | N |
| NA-05 | no_answer | 气候变暖对海龟的性别比例有什么影响？ | N | N | N | N | N | N | N | N |

（Y=该题 top5 命中 expected_chunks；N=未命中。NA-* 行恒为 N，因口径是「零命中」才算拒答成功——见补充证据 2。）

## 延迟账（重要，不能只看召回）
- rerank 开启后 P50 **1381–1588ms**、P95 **2065–2180ms**（4000/512 预算下），远超 800–1000ms 验收线。
- 原 160/1600 配置虽快（P95 950ms），但质量 0.52。
- **在质量没过线的前提下，rerank 的延迟成本没有换来可用收益**。

## 补充证据（Lead 指定两项）

**1. D 臂熔断降级与 B 臂逐题等价（原始字段级比对）**

逐题比对 `joint-hybrid-degraded.json` 与 `joint-hybrid.json` 的 top5 `(chunkId, score, source)` 三元组：**30/30 题完全一致，差异集合为空**。sidecar 挂掉 + 熔断打开后走浅池路径，输出与 `rerank=false` 完全同序，P95 72ms。这是 S7「候选深度与 rerank 解耦」的直接验收证据。
（复现：对两份 json 的 `results[].hits` 逐题对比即可，无脚本依赖。）

**2. no_answer 拒答 0.00 的成因（口径说明，不计入 G1/G2 得失）**

`run_baseline.py` 的拒答口径是「**零命中**才算正确拒答」。5 道 NA 题在各臂都至少返回 1 条命中，因此拒答率恒为 0：

| 臂 | NA 题命中条数 | 首条分数 |
|---|---|---|
| A vector | 1 / 1 / 1 / 1 / 2 | 0.509–0.708（向量相似度，无下限） |
| B / S4 hybrid | 5 / 5 / 6 / 5 / 5 | hybrid 0.544–0.707 打头，后随 4–5 条 bm25 0.015–0.016 |
| S3 vector+rerank | 1 / 1 / 1 / 1 / 2 | rerankScore −4.07 / −1.01 / +2.50 / −2.56 / −8.48 |

结论：

- **hybrid 侧**：BM25 通道无阈值过滤（bm25 命中分 ~0.016，几乎等于「命中一个词」），任何 query 都会带回 4–5 条尾部，结构上不可能出现零命中 → **拒答率 0.00 是设计使然，不是 G1 引入的回退**。
- **rerank 侧**：S3 的 5 道 NA 题里 4 道 rerankScore 为**显著负值**（−4.07 / −1.01 / −2.56 / −8.48，仅 NA-03 为 +2.50）→ **rerank 模型本身携带拒答信号**，只要加一条绝对分数阈值即可拒掉这些题。这是本轮唯一的正面副产品，建议作为后续「拒答阈值」工作的切入点（不在本轮 gate 内）。
- 因此 `correct_refusal_rate` 在 A/B/C/D/S1–S4 全为 0.00，**各臂之间不可区分**，不作为配置优劣依据。

**3. 延迟口径脚注（gate 4 的可复核性）**

`summary.latency_ms` 含 5 道 NA 题；NA 题在 rerank 臂耗明显更低（S1: 105–202ms，S3: 137–334ms，命中少且 chunk 短），会轻微拉低 P50。按**仅答案题（25 题）**重算：

| 臂 | 答案题 P50 | 答案题 P95 | 全 30 题 P50/P95（summary） |
|---|---:|---:|---:|
| A | 47 | 135 | 46 / 127 |
| B(S4) | 56 | 95 | 54 / 94 |
| S1 | 1677 | 2187 | 1588 / 2180 |
| S3 | 1496 | 2128 | 1381 / 2065 |

两种口径下 gate 4 结论相同：S1/S3 的 P95 增量 ≈ +2050ms，**远超 800–1000ms**。

## 复现命令
```powershell
# 冻结构建 + sidecar
# ⚠️ 2026-12-20 起：CPU venv 与 %TEMP%\p1poc\models 已删，模型迁到 D:\Models\bge-reranker-base。
#    新写法：& "%TEMP%\p1poc-gpu\Scripts\python.exe" tools\rerank\serve_rerank.py --port 8010 --device cpu
#    （--model-dir 可省，默认已是 D:\Models\bge-reranker-base；需重装 CPU venv 时见 gpu-bench.md §0）
cd spring-ai-rag-agent-manage-admin; mvn -o "-Dmaven.test.skip=true" package
copy target\spring-ai-rag-agent-manage-admin-0.0.1-SNAPSHOT.jar %TEMP%\s5b.jar
$env:OMP_NUM_THREADS="12"
& "$env:TEMP\p1poc\venv\Scripts\python.exe" tools\rerank\serve_rerank.py --port 8010 ^
  --model-dir "$env:TEMP\p1poc\models\models\BAAI--bge-reranker-base\snapshots\master"

# 每配置：起 App → 预热 3 题 → 跑 30 题
$env:SERVER_PORT="8089"; $env:SPRING_PROFILES_ACTIVE="local"; $env:APP_AUTH_CAPTCHA_ENABLED="false"
# S1
$env:APP_RETRIEVAL_MODE="hybrid"; $env:APP_RETRIEVAL_RERANK_ENABLED="true"
$env:APP_RETRIEVAL_DENSE_WEIGHT="1.0"; $env:APP_RETRIEVAL_RERANK_CHAR_BUDGET="4000"
$env:APP_RETRIEVAL_RERANK_MAX_DOC_CHARS="512"; $env:APP_RETRIEVAL_RERANK_TIMEOUT_MS="2000"
python tools/eval/run_baseline.py --out docs/eval/sweep-s1.json --mode hybrid --collection kb_chunks_v2 --system "S1"
# S2: hybrid / rerank=false / DENSE_WEIGHT=0.7
# S3: vector  / rerank=true  / budget 4000,512,2000
# S4: hybrid / rerank=false / DENSE_WEIGHT=1.0
```

## 文件
| 文件 | 内容 |
|---|---|
| `joint-vector.json` / `joint-hybrid.json` / `joint-hybrid-rerank.json` / `joint-hybrid-degraded.json` | 四臂 A/B/C/D |
| `joint-hybrid-w1.json` | w1 首轮 |
| `sweep-s1..s4.json` | 本轮参数扫 |
