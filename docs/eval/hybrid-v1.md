# G1 混合检索（dense + BM25 + RRF）质量验证（golden-set-v1）

> **口径声明（先读）**：本文件按 Lead 要求，以**本次同构建、同 DB、同脚本的成对实验**为准。
> 历史 `baseline-vector-v1.json`（23:03）只作「P0 基线快照」并列展示，**不用作 gate 分母**。
> **nDCG 口径修正（P1.1-S17）**：同一 span 只在首次出现的 rank 计一次分；本文 nDCG 已按修正口径重算（旧值见各表括注），详见 `joint-g1g2-v2.md`「指标口径修正记录」。

## 一句话结论

**G1 单轮不达 gate。** 官方口径（rerank 关闭、候选=topN）：Recall@5 **0.64 → 0.72（+8pp）**，差 2pp 到 +10pp 门槛、距 0.85 差 13pp → **未通过**。
但**同一份种子、同一份代码，候选深度一变，结论就翻面**：深度=20 时是 **0.52（−12pp，明确回退）**。而这个深度**由 `rerank.enabled` 间接控制，默认配置走的正是深 20 那条路**。详见「三态实验」。

## 三态实验（同一构建、同一种子、只改一个变量）

| 态 | rerank.enabled | 候选深度 | Recall@5 | direct | para | table | multi | 说明 |
|---|---|---|---:|---:|---:|---:|---:|---|
| A 本次 vector 对照 | false | 5（纯向量） | **0.64** | 0.875 | 0.667 | 0.25 | 0.50 | 与 23:03 基线 30/30 逐题相同 |
| B hybrid 浅池 | false | 5 | **0.72** | 0.875 | 0.556 | **1.00** | 0.50 | 下文主结果；`hybrid-v1.json` |
| C hybrid 深池 | true（sidecar 不通→原序） | 20 | **0.52** | 0.625 | 0.444 | 0.50 | 0.50 | `hybrid-v1-rrf-depth20.json` |

- C 态与 23:26 那轮「0.52」**逐题 30/30、top5 chunkId 30/30 完全一致** → **0.52 的来源已定位，不是环境漂移、不是种子变化、不是旧 jar**，而是**候选池=20**。
- 代码证据：`RecallService.java:92-95`
  `candidateLimit = rerankService.isEnabled() ? min(max-candidates, topN×candidate-factor) : topN`
  → **深度被 rerank 开关绑死**。默认配置 `app.retrieval.rerank.enabled=true`，所以**默认部署走的是 C 态（0.52）**，不是 B 态。

### 为什么深池更差（机制，已实测）
RRF 无加权，`fused = Σ 1/(60+rank)`。池子只有 5 条时，每路只有 5 个候选，单侧第 1（0.0164）与单侧第 5（0.0154）差距很小、且共现项少；池子扩到 20 后：
- 两侧共现的弱候选大量涌现（两侧各第 1 = 0.0328；BM25 第 19 + dense 第 1 ≈ 0.0290），
- 单侧第 1 仍只有 0.0164，
→ **dense 的强命中被「双列表尾部共现」成片压下去**。D05 实测：dense 0.763 在 B 态排第 4（仍在 top5），在 C 态直接**掉出 top5**。
所以这不是「0.72 好、0.52 坏」的随机抖动，而是**RRF 未加权 + 池子放大**的确定性后果。

## 主结果（B 态：rerank 关闭、候选=topN，本次对照 vs 本次 hybrid）

| 指标 | 本次 vector（A） | 本次 hybrid（B） | Δ | gate |
|---|---:|---:|---:|---|
| Recall@5 | 0.64（16/25） | **0.72（18/25）** | **+8pp** | 未达 +10pp / 0.85 → **不通过** |
| MRR@5 | 0.3913 | 0.3840 | −0.0073 | — |
| nDCG@5 | 0.4533 | 0.4655 | +0.0122 | —（S17 口径修正值；旧 0.4860 / 0.5062） |
| 正确拒答率 | 0.00（0/5） | 0.00（0/5） | 0 | 无改善 |
| 延迟 P50 | 51.0 ms | 58.5 ms | **+7.5 ms** | — |
| 延迟 P95 | 138.4 ms | 128.9 ms | **−9.5 ms** | 增量 ≤300 ms **达标** |

（C 态延迟：P50 134.5 / P95 690.5 ms —— 深池 + 每次 rerank 超时等待的代价，远超 300 ms 验收线。这条也要算进 G2 的成本账。）

### 分层（A→B）
| 难度 | A Recall@5 | B Recall@5 | Δ | MRR A→B | nDCG A→B |
|---|---:|---:|---:|---:|---:|
| direct（8） | 0.875 | 0.875 | 0 | 0.5938 → 0.4875 | 0.6615 → 0.5794 |
| paraphrase（9） | 0.6667 | 0.5556 | **−0.111** | 0.3556 → 0.2778 | 0.4345 → 0.3470 |
| table（4） | 0.2500 | **1.0000** | **+0.750** | 0.1250 → 0.3000 | 0.1577 → 0.4698 |
| multi_doc（4） | 0.5000 | 0.5000 | 0 | 0.3333 → 0.5000 | 0.3750 → 0.5000 |

**读法**：表格题 4/4 全中，是 BM25 精确匹配的实打实胜利；direct 命中率持平但首位精度下滑（D05 真答案 1→4）；paraphrase 唯一失分为 P02。

### 逐题变化（相对**本次 vector 对照 A**，不是历史基线）
| 题号 | 难度 | A | B | 说明 |
|---|---|---|---|---|
| P02 | paraphrase | PASS（rank 5） | **FAIL** | 真答案 seq22 在 A 是第 5；B 里一个纯 BM25 命中（seq33，dense 0.016）占第 4，把它挤出 top5 |
| T02 | table | FAIL | **PASS（rank 4）** | BM25 拉起目标表格行，两路共现 → 进前 5 |
| T03 | table | FAIL | **PASS** | 同上 |
| T04 | table | FAIL | **PASS** | 同上 |

其余 26 题命中状态不变。

## no_answer 拒答率 0.00：是口径，不是回退

| 题 | vector（A）返回条数 / top 分 | hybrid（B）返回条数 / 来源 |
|---|---|---|
| NA-01 | 1 / 0.533 | 5（第 1 是 dense 0.533，后 4 条纯 bm25 0.016） |
| NA-02 | 1 / 0.544 | 5（第 1 hybrid 0.544） |
| NA-03 | 1 / 0.708 | 6（第 1 hybrid 0.707） |
| NA-04 | 1 / 0.533 | 5 |
| NA-05 | 2 / 0.509（第 2 条 0.502） | 5 |

- **hybrid 没有把拒答变得更糟**：每题第 1 名的 dense 分与 vector 完全一致（0.533/0.544/0.707/0.533/0.509）——即 **dense 侧的噪声本来就在**，vector 同样答不了「无答案」。
- 差异只在**尾部**：G1 设计上阈值只过滤 dense、BM25 不做阈值过滤、融合后也不再受 threshold 限制，所以 vector 的 1–2 条变成 5–6 条。
- 结论：拒答率 0.00 是**P0 与 G1 共有的口径缺陷**（top1 已被噪声占据），不是 G1 引入的新问题；修它要靠 G2 rerank 或「BM25 也套阈值」，检索端改不动。

## 稳定性与正确性证据

- **vector 对照 vs 23:03 基线**：30/30 题 `passed`、`first_hit_rank`、top5 `chunkId`、`score` 全部相同 → 种子/DB/解析自基线以来未变。原始字段：`docs/eval/sanity-vector-vs-baseline.json`（`identical_questions: 30`, `total_questions: 30`, 含逐题 chunkIds/scores 双份快照）。
- **B 态独立复跑两次**：30/30 `passed` 一致，Recall/MRR/nDCG 完全相同。
- **C 态 vs 23:26 首轮**：30/30 `passed` 与 top5 chunkId 完全一致 → 0.52 可稳定复现。
- **v2 行数校验**：`kb_chunks_v2` `count(*)` = **645** == `document_chunk` = **645**（全 embedded）。
- rebuild：`POST /api/admin/search/rebuild` → `DONE, expected=645, inserted=645, failedBatches=0, elapsedMs=20081`（首轮曾因 `BM25 function accepts no params` 失败，Claude 改为 text 字段 analyzer 后通过）。
- 全程 `rerank=false`（B/A），/ 8010 不可达（C），零 LLM 调用。

## 判定与建议（供 Lead / G2）

1. **按原 gate：不通过。** B 态 0.72（+8pp）< 0.74（+10pp），也 < 0.85。**不可写成通过。**
2. 但结论不能停在 0.72：**默认配置（rerank=true）实际是 C 态 0.52**。所以 G1 目前的真实交付状态是「**装上 G2 才可能变好，G2 不装反而回退 12pp**」——这是**集成缺陷**，不是调参问题。
3. 最小修复（按性价比排序）：
   - **解绑**：`candidateLimit` 不应由 `rerank.enabled` 决定；应独立配置，或至少在 rerank 不可用时回退到 `topN` 而非保持深池。
   - **加权 RRF**：`w_dense > w_bm25`（2:1），或对「单侧第 1」补位——这条同时能救回 P02（B 态即 19/25 = 0.76 过线，C 态也能止血）。
   - **BM25 套阈值 / 保底截断**，再谈拒答率。
4. 延迟账：B 态 +7.5ms 合格；C 态 P95 690ms **超出 300ms 验收线**，且这是 sidecar 不通时的超时等待——G2 上线前必须确认 sidecar 常驻，否则等于用 690ms 换一个更差的结果。

## 复现命令

```powershell
# 冻结当前构建（避免与 G2 编辑互相干扰）
cd spring-ai-rag-agent-manage-admin
mvn -o "-Dmaven.test.skip=true" package
copy target\spring-ai-rag-agent-manage-admin-0.0.1-SNAPSHOT.jar %TEMP%\s4b.jar

# A 态：vector
$env:SERVER_PORT="8089"; $env:SPRING_PROFILES_ACTIVE="local"; $env:APP_AUTH_CAPTCHA_ENABLED="false"
$env:APP_RETRIEVAL_MODE="vector"; $env:APP_RETRIEVAL_RERANK_ENABLED="false"
java -jar %TEMP%\s4b.jar
python tools/eval/run_baseline.py --out docs/eval/hybrid-v1-vector.json \
  --system "S4b same-build control: vector-only" --mode vector

# B 态：hybrid 浅池
$env:APP_RETRIEVAL_MODE="hybrid"    # rerank 仍为 false
java -jar %TEMP%\s4b.jar
python tools/eval/run_baseline.py --out docs/eval/hybrid-v1.json \
  --system "G1 hybrid (dense+BM25, RRF k=60)" --mode hybrid --collection kb_chunks_v2

# C 态：hybrid 深池（打开 rerank 但不提供 sidecar，原序降级）
$env:APP_RETRIEVAL_RERANK_ENABLED="true"; $env:APP_RETRIEVAL_RERANK_ENDPOINT="http://localhost:8010"
java -jar %TEMP%\s4b.jar
python tools/eval/run_baseline.py --out docs/eval/hybrid-v1-rrf-depth20.json \
  --system "G1 hybrid, depth=20" --mode hybrid --collection kb_chunks_v2
```

口径：30 题逐题 `POST /api/knowledge-bases/{kbId}/recall-test`，只传 `question`；topN/threshold 由各库 `kb_qa_config` 决定；`expected_spans` 出现在 top5 命中内容即算命中；no_answer 题 top5 全空才算正确拒答。

## 文件对照

| 文件 | 内容 | 状态 |
|---|---|---|
| `hybrid-v1-vector.json` | 本次 vector 对照（A，0.64） | 权威 |
| `hybrid-v1.json` | 本次 hybrid 浅池（B，0.72，**主结果**） | 权威 |
| `hybrid-v1-rrf-depth20.json` | hybrid 深池（C，0.52，默认配置实际状态） | 权威（反证） |
| `sanity-vector-vs-baseline.json` | A vs 历史基线 30/30 逐字段对比 | 证据 |
| `baseline-vector-v1.*` | P0 基线快照（23:03） | 仅参照 |
