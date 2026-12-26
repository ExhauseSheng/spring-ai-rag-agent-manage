# 评测门禁（A2）

一条命令跑 golden-set → 产品内置 Eval API 逐题结果 → 对比基线 → PASS/FAIL/ERROR 退出码。

## 前置
- 脚本**不负责起停服务**：先手动起 809x 服务并指向独立评测库（禁止线上库），Milvus/Ollama 可用、captcha 关闭。
- **实验参数由服务端/知识库配置决定**：`top_n / threshold / mode / rerank` 都在服务或 `kb_qa_config` 里；门禁不覆盖它们，只做声明与探针校验。
- 换库 / 换集合 / 换模式 / 换 embedding / 改 top_n/threshold → **必须重新生成基线**；旧基线比对无意义。
- 基线**禁止手改**，只能由 `run_baseline.py` 生成后 `slim_baseline.py` 瘦身。

## 生成基线（全量只落 target，瘦身版入库）
```powershell
$env:RAG_ADMIN_PASSWORD="<密码>"
python tools/eval/run_baseline.py --base-url http://127.0.0.1:8090 --golden docs/eval/golden-set-v2.json --out target/gate-baseline-full.json --mode vector --db-label s44v_ab
python tools/eval/slim_baseline.py --in target/gate-baseline-full.json --out docs/eval/gate-baseline-v2.json
```
```bash
export RAG_ADMIN_PASSWORD="<密码>"
python tools/eval/run_baseline.py --base-url http://127.0.0.1:8090 \
  --golden docs/eval/golden-set-v2.json --out target/gate-baseline-full.json \
  --mode vector --db-label s44v_ab
python tools/eval/slim_baseline.py --in target/gate-baseline-full.json \
  --out docs/eval/gate-baseline-v2.json
```

## 跑门禁（Windows PowerShell）
```powershell
$env:RAG_ADMIN_PASSWORD="<密码>"
python tools/eval/gate.py --base-url http://127.0.0.1:8090 --dataset docs/eval/golden-set-v2.json --baseline docs/eval/gate-baseline-v2.json
```
Linux/macOS 等价：`RAG_ADMIN_PASSWORD=... python tools/eval/gate.py ...`。
`--mode` / `--rerank` 仅作**声明**（不覆盖服务配置），默认取基线 `effective`。

## 判定
- **ERROR（退出码 2）**：实验设置/基线/连接/探针失败——本次不是基线那套实验（声明/实测 mode、rerank、top_n、threshold 不一致）。
- **FAIL（退出码 1）**：同一实验下质量退化——`LOSE`（基线通过→本次不通过）、`REGRESS`（单题 nDCG@5 下降 >1e-9）、或 passed/recall@5/mrr@5 低于基线。
- **PASS（退出码 0）**：三条全过。报告 `docs/eval/gate-last.json`（gitignore）。

## 口径
- 门禁测的是**检索层**（recall-test：期望原文是否在前 5 条），**不生成答案**；PASS 只代表检索没退化。
- 评测结果里的 `correct_refusal_rate` 是检索侧无答案识别率（基线不保留该字段），与生成层拒答不是一回事。

## 基线的信任边界
- 内部恒等式（recall/mrr/ndcg/逐题校验和）+ dataset 分母校验，能拦住单点改数和无意识错。
- “整份伪造且把所有内部关系都算对”数学上拦不住（任何内部自洽体系都这样，不是实现问题）。
- 因此任何基线改动必须 `git diff docs/eval/gate-baseline-v2.json` 人工审；gate 每次报告头打印基线 SHA-256 + mtime（有 `source_run_id` 就附带展示，不校验）。
- 报告头打印的 `baseline sha256` 按**行尾归一**计算：先把 `\r\n` 换成 `\n`，再把孤立 `\r` 换成 `\n`；同一份 git 提交在 Windows / Linux / 老 Mac 检出得到同一个值；基线文件本身不做任何改写。
- `58a1a043…`（原始字节口径）与 `420040df…`（行尾归一后口径）是同一份文件的两个口径；历史日志里打印的 `58a1a043…` 不可与新日志横向比对。
- 更强做法（绑服务端 runId 作外部锚）记 B 批候选：我们频繁建/删副本库，绑 DB 会天天误报。

## B1-A：查表题路由 + 宽松口径（v3 基线）

**基线 v3**（v2 保留原样，禁止覆盖）：`gate-baseline-v3.json` 由
`run_baseline.py --table-route off --loose-radius 3` + `slim_baseline.py` 生成，两个指纹：
- `strict_results_sha256`：只对 `{id, passed, ndcg_at_5}` 投影计算，**必须等于 v2 的 `results_sha256`**
  （`05ce554f…c560f0`）——证明严格结果逐题未变；
- `results_sha256`：对完整 v3 rows（含 loose 字段）计算，防混改。

```powershell
$env:RAG_ADMIN_PASSWORD="<密码>"
python tools/eval/run_baseline.py --base-url http://127.0.0.1:8097 --golden docs/eval/golden-set-v2.json `
  --out target/gate-baseline-v3-full.json --mode vector --table-route off --loose-radius 3 `
  --db-name <隔离库> --db-password <口令> --db-label <隔离库>
python tools/eval/slim_baseline.py --in target/gate-baseline-v3-full.json --out docs/eval/gate-baseline-v3.json
```

**验收臂**：服务用 `--app.retrieval.table-route.enabled=true` 启动，再
`run_baseline.py --table-route on --mode vector`（路由题允许逐题 hybrid）；门禁加
`--min-strict-passed 48 --min-table-passed 4 --db-name <隔离库>`。

**判定（B1-A 起）**
- **严格**：`LOSE=0`、`REGRESS=0`、`passed` 不低于基线，且 **`passed ≥ --min-strict-passed`（默认 48，按整数题数判）**。
  浮点 `0.6076` 不能直接比：48/79 = 0.60759494 差 5e-6 会误判。
- **表题 ≥4 单独达标**：`--min-table-passed`（默认 4）；`table` 组题数不够时 FAIL（防「表题 1/4 + 其它题 +3」凑到 48）。
  报告 JSON 落盘 `table_passed / table_count / min_table_passed` 三个键，终端打印 `表题: X/Y（验收线 ≥ N）`。
- **拒答**：`correct_refusal_rate` 不得低于基线（防路由把 no_answer 变成有命中）。
- **宽松（只诊断，不参与 PASS/FAIL）**：`recall@5_loose` / `loose_ndcg@5` 照常打印（给了 `--db-name` 才算）。
  口径：top5 命中 chunk ∪ 同文档 `seq ± radius`（默认 3，±5 仅对照），**只读隔离库 `document_chunk`**，
  不跨文档、不跨行去重；span 命中与 nDCG 公式与严格同口径。**生产代码不参与**（聊天不带邻居，不加 prompt 成本）。
- 非路由题的 `retrievalMode` 必须等于基线；路由题允许 `hybrid` 或回退 `vector`（`tableRouteFallback=true`），
  回退不等于降级噪声，gate 只在「路由题却没走 hybrid 且未标回退」时报 ERROR。

## B1-B：多跳分解 + 真实 ±3 上下文（v4 基线）

**核心完整性约束**：`contextText` 由 `RecallService` 单一生成（own chunk + 同文档 `seq±3`），
Chat prompt 与 eval/gate loose **读同一份文本**；Python 不再 rebuild DB 邻接（v3 的 legacy DB loose 仅留档）。

**v4 基线**（v3 不覆盖）：
```powershell
$env:RAG_ADMIN_PASSWORD="<密码>"
python tools/eval/run_baseline.py --base-url http://127.0.0.1:8097 --golden docs/eval/golden-set-v2.json `
  --out target/gate-baseline-v4-full.json --mode vector --table-route off --multihop off --loose-radius 3
python tools/eval/slim_baseline.py --in target/gate-baseline-v4-full.json --out docs/eval/gate-baseline-v4.json
```
服务端需 `--app.retrieval.context.enabled=true`（radius 3 / 12000 / 2400）。严格 rows 应与 v3 相同
（`strict_results_sha256` = v2 的 `results_sha256`），loose 由 `contextText` 计算（不连 DB）。

**B 验收臂**：服务再加 `--app.retrieval.table-route.enabled=true --app.retrieval.multihop.enabled=true`；
门禁 **必须显式** `--min-strict-passed 55 --min-multihop-passed 10`（缺这两个参数视为无效）：

```powershell
python tools/eval/gate.py --base-url http://127.0.0.1:8097 --dataset docs/eval/golden-set-v2.json `
  --baseline docs/eval/gate-baseline-v4.json --min-strict-passed 55 --min-multihop-passed 10 `
  --min-table-passed 4
python tools/eval/gate.py ... --min-strict-passed 56   # 负控：应 FAIL
python tools/eval/gate.py ... --min-multihop-passed 11  # 负控：应 FAIL
```

**判定（B1-B 起）**
- 严格：`LOSE=0`、`REGRESS=0`、`passed ≥ --min-strict-passed`（B 用 55）、`table ≥ 4`、
  `multihop(multi_doc+multi_segment) ≥ --min-multihop-passed`（B 用 10）；
  `direct` / `paraphrase` 组 passed **不得低于基线**（D07 拆了也不能掉）。
- 拒答：`correct_refusal_rate ≥ 基线`。
- loose：`recall@5_loose` 读 `contextText`，**只报不判**；报告附 `contextChars/contextTruncated`。
- 报告 JSON 新增 `min_multihop_passed` / `group_counts`（v4 基线也存 `group_counts`）。

**误伤面**：规则只收「显式速查表/答案表」与「第 N 题 + 查找词」；产品侧「第 3 题答案是什么」这类无答案题
在路由层无法判定答案存在性，会命中——靠 20 道 no_answer 拒答不降守住，`event=table_route` 日志可监控命中面。