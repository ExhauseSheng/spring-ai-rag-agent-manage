# Tool 评测集 v1（60 表格题 + 34 普通题）

文件：`docs/eval/tool-set-v1.json`（数据，不写库）。配套测试：`ToolEvalSetTest`（gate 级，隔离 schema + 模拟 A6 语义召回）。

## 数据集

- fixtures：`roster`（一年级三班花名册）、`contract`（采购合同台账）、`notes`（会议备注表，全 review）、
  `empty`（空白统计表，0 行）、`cross-kb`（跨库花名册 kb2）、`types`（类型演示表）、`60rows`（一年级长名单）。
- 60 表格题分布：count 15、aggregate 10、rank 8、lookup 8、enum 7、column 7、ref 5。
- 34 普通题：direct/paraphrase/no_answer/product-op/usage/无表。

## Gate 级结果（2026-12-28，`ToolEvalSetTest`）

| 指标 | 目标 | 实测 |
|---|---|---|
| 表格题工具召回 | ≥57/60（95%） | **60/60（100%）** |
| 普通题误触发 | 0/34（<2%） | **0/34** |
| 分类器/Probe | 弱规则一次 probe + 0.45 阈值 + 实体 token | 同 B2 口径 |

> 说明：本结果验证「问题 → 是否进 Tool」的路由与召回；表格内值正确性由
> `TableToolQueryServiceDbTest`（38 用例：与独立 SQL 对照、null/合并/类型/精度/截断/预算/只读）覆盖。
> 评测用**真 gate + 真 DB exact fallback**（向量检索返回空，走 caption/列名与实体片段回退），不依赖真实 Milvus/embedding。

## app 级实测（e2e profile，8097，2026-12-28）

- 有效证据为 **e2e profile**：datasource `b6_tool_app_e2e`、Redis DB=3、Milvus `kb_chunks_v2_e2e`、
  （cards 若开）`kb_table_cards_b6_e2e`；早先 local profile 日志作废。
- 工具问 1（rank）：2.641s，calls=2，答案「张三 120.5」，cost $0.00101065；
- 工具问 2（count）：1.796s，calls=2，答案「4 人」，cost $0.00093302；
- 普通题（RAG）：0.271s，拒答，meta 无 toolAgent；tool-off 对照同样无 toolAgent。
- 延迟达标（≤8s）；**成本未达标**（≈¥0.0067–0.0073/问 > ¥0.003，Stage1 每轮 8 工具 schema ~6k prompt tokens）。
- 证据：`_leader/dispatch/b6rev/app-evidence.md` + `app-on-e2e.log`/`app-off-e2e.log`。

## 强规则贡献臂（gate-only）

- 主臂（真 gate + 真 DB exact fallback）：**60/60**、普通 **0/34**、missed=[]。
- 强规则禁用臂（只走弱规则+probe/LLM）：**41/60** —— 其余 19 题依赖表名/引用/列/精确号等强规则；
  这不代表生产召回下降，只用于标明强规则贡献与 gate-only 范围。

## 未覆盖

- p95 需更大样本（当前 3 样本 max 2.641s）；「有表但数据不足」no_answer 端到端可补 1 例。
- 成本：≈¥0.007/问 > ¥0.003；用户决定 B6 默认关先收口，启用前做 schema 压缩/工具子集。
- app 级未覆盖 search_kb（e2e 问答只用了 search_tables/rank_rows/count_table_rows）；auth 修复由单测+真实 RecallService 探针覆盖。

## 复现

```bash
mvn -o -pl spring-ai-rag-agent-manage-admin test -Dtest=ToolEvalSetTest
```
测试日志会打印 `EVAL_TABLE_RECALL=…/60` 与 `EVAL_NORMAL_FALSE_POSITIVE=…/20`；
数据库为 `table_b6_eval_<pid>_<hex>`，`@AfterAll` DROP。