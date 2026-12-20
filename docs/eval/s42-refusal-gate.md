# P1.2-S42 拒答门：标定、结论与验收

> 日期：2026-12-21 ｜ 题库：`golden-set-v2`（99 题）｜ 副本库：`spring_ai_rag_agent_manage_s31`
> 结论先行：**绝对 BM25 门槛无法分离真假命中**（保表格就必须放 N20），因此**不加 `lexical-gate` 配置**；拒答改由**生成层**承担，检索侧只新增 `bm25Score` 可观测字段。实测两臂拒答 **19/20**，可答题与基线逐题一致。

## 1. 阶段 0：只读标定（直连 Milvus，无代码改动）

- 取分方式：`POST /v2/vectordb/entities/search`，`data:[query]`、`annsField:sparse`、`metricType:BM25`，filter `kb_id`；dense 侧用 Ollama embedding + `kb_chunks_s31` COSINE。
- **与线上一致**：collection 的 `text` 字段 `analyzer_params={"type":"chinese"}`，BM25 function `text → sparse`；应用发的是 `EmbeddedText(query)`（query = `question.strip()`，改写默认关闭），与标定所用查询串相同，analyzer 由服务端同一 function 应用 → 同一量纲。
- 分数按“**期望 span 所在 chunk 的 raw bm25 分 + 名次**”给：

| 题 | 期望 chunk bm25 | BM25 名次 | 期望 chunk dense | dense 名次 |
|---|---:|---:|---:|---:|
| T01 | 22.734 | 1 | 0.615 | 2 |
| T02 | 29.976 | 1 | 0.538 | 8 |
| T03 | **22.331** | 4 | 不在 top20 | — |
| T04 | **27.246** | 1 | 不在 top20 | — |

- 假命中（no_answer）top1 raw bm25：N10–N20 = 11.29/11.09/**21.37**/13.62/8.32/11.04/14.81/7.95/8.51/8.32/**23.81**；N06–N09 = 11.53/11.81/11.29/**37.35**；NA-01..05 = 9.92/10.74/**35.01**/15.66/11.06。
- 参照 10 道可答题：bm25 top1 9.52–55.27。

**可分离性：不能。** 死结：
1. 保表格必须 gate ≤ **22.331**（T03 的 dense 不在 top20，只能靠词法）；
2. 但 gate ≤22.331 时 **N20（23.81，dense 0.412 < 阈值）获得词法证据**，拒答 9→8；
3. 要挡 N20 需 gate >23.81，则 **T03 被挡**，表格 4/4→3/4；
4. NA-03（35.01）、N09（37.35）**高于全部表格真命中**且 dense 已过阈值，任何门槛都拒不掉。

## 2. 实现（无 lexical-gate 配置）

- `HybridRetrievalService`：`fuse/accumulate` 额外回传 raw `bm25Score` → `HybridHit`（融合与排序口径不变）。
- `RecallResult.Hit` 增 `bm25Score`；`RecallService` 透传（vector 模式为 null）。
- `RefusalSignal`（新）：罕见 token `<<KB_NO_ANSWER_7f3c9a2e>>`；判定 = **trim 后全等**（token 或 `REFUSAL_ANSWER`），绝不用 contains；`sanitize()` 把泄漏 token 替换为标准话术。
- `ChatService`：system prompt 追加“先核对资料；资料不足只输出 token；不得用资料外常识补全人物关系/生平/奖项/日期/数字”；同步与**流式**都映射为标准话术 `REFUSAL_ANSWER`，`refusal=true`、`citations=[]`；流式缓冲开头，token/标准话术前缀不发原文，完成时只补发一次标准话术。
- 流式复核修复：①缓冲期未发送（模型只输出标准话术前缀、少句号）时，流结束补发缓冲内容，避免空气泡；②normal 模式尾部保留 `TOKEN.length()-1` 字符，token 跨片不再泄漏；均有单测。
- `ChatSessionService.loadMessages`：回显时 token → 标准话术；`ChatClientProvider` memory filter 过滤 token 消息，避免污染后续上下文。
- 前端 `RecallTestView`：新增「BM25 分」列（诊断用），纯 BM25 命中的 `score` 仍为 RRF 融合分并加 tooltip 说明。

## 3. 验收（两条臂，端到端 chat + recall-test）

| 臂 | 拒答（20 no_answer） | 可答题通过（strict） | 与基线逐题比对 | 表格 | 误伤（可答被拒） |
|---|---:|---:|---|---|---:|
| 主臂 hybrid 无精排 | **19/20** | **44/79** | vs `v2-E.json`：gain 0 / lose 0 | **4/4** | 0 |
| 次臂 vector + GPU 精排 | **19/20** | **49/79** | vs `v2-Ffix.json`：gain 0 / lose 0 | T02（与 Ffix 相同） | 1（SYN-24） |

- 两臂唯一未拒：**NA-01**（“珀金的妻子是谁”）→ 模型编造 “Jemima Lubbock”；已在 prompt 增加“禁止资料外常识”仍出现，属残余幻觉（1/20）。
- 延迟（chat 端到端）：主臂 P50 648ms / P95 2184ms；次臂 P50 541ms / P95 1673ms（DeepSeek）。
- 成本：188 次问答、prompt 合计 1.53M tokens（历史累积主导，平均 5307/次），拒答指令约 +90 tokens/次 ≈ **+1.1%**；**无额外模型调用**。
- 单测：**302 个用例全绿**（291 → +11：token 全等/反例、同步拒答、流式 token 拆分/标准话术/前缀兜底/跨片不泄漏、bm25 透传、hybrid/recall 传递）。逐题证据见 `s42-acceptance.md`。

## 4. 运维发现（重要）

- sidecar 用 `localhost:8010` 时，Windows 上 IPv6 回退导致**每次请求客户端多 ~2.2s**（服务端 score 仅 50–200ms）；改 `127.0.0.1:8010` 后客户端 47–53ms。GPU 精排臂已用 `127.0.0.1`；建议配置默认/文档统一写 `127.0.0.1`。
- 本机 `bge-reranker-base` fp16 GPU 实测（20×500 字）：服务端 tokenize 2–3ms、H2D 0.7–3.5ms、forward **42–50ms**（预热后），显存 ~648MB。

## 5. 结论

- **检索层拒答门不可行**（数据见 §1），配置项不引入；`bm25Score` 仅作可观测/诊断。
- **生成层拒答成立**：两臂均 19/20，可答题逐题不回退，主臂表格 4/4，误伤 ≤1。
- 残余：NA-01 幻觉；SYN-24 在 GPU 精排臂被误拒（1 题）。