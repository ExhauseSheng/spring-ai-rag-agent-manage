# 按知识库配置检索方式（P1.2-S45）

> 日期：2026-12-21 ｜ V13 ｜ 默认 NULL = 跟随全局，行为与 S42 逐项一致

## 1. 为什么

统一“一套检索配置”不适合所有库：

- **表格/答案速查表型**：实测表格 4 题 —— 向量无精排 1/4、**混合检索无精排 4/4**、向量+精排 2/4、全池精排 1/4 → 表格靠词法路，精排对表格负向。
- **文档/叙述型**：GPU 精排 49/79（P95 ≈110ms）。

因此支持按库选择：**表格型 = hybrid + 精排关**，**文档型 = vector + 精排开**。

## 2. 数据模型（V13）

`kb_qa_config` 新增两列：

| 列 | 类型 | 语义 |
|---|---|---|
| `retrieval_mode` | `VARCHAR(16) NULL` | `NULL`=跟随全局 `app.retrieval.mode`；`vector`/`hybrid` |
| `rerank_enabled` | `TINYINT NULL` | `NULL`=跟随全局 `app.retrieval.rerank.enabled`；1/0 |

- 旧行保持 NULL：**默认行为与 S42 完全一致**（硬回归项）。
- 写入预设时展开为**显式值**落库；库里不存 `doc`/`table` 字样，策略以后修改不会影响旧库。
- `NULL` 是唯一“跟随全局”的表示，不允许空串/`default` 伪值。

## 3. 三预设（前端卡片，纯 UI 快捷填充）

| 预设 | 展开为 | 说明 |
|---|---|---|
| 跟随全局 `inherit` | 两列置 `NULL` | 清除本库覆盖 |
| 文档型 `doc` | `vector` + 精排开 | 依赖本地 rerank sidecar（`tools/rerank`，端口 8010）；**sidecar 不在时按现有熔断退化为纯向量，不影响可答性，只是分数略降** |
| 表格型 `table` | `hybrid` + 精排关 | 表格/答案速查表类召回更好；需该库 ≥ 最少片段数 |
| 自定义 `custom` | 用户分别选 `vector/hybrid` 与精排开关 | 用户改任一细项时卡片自动切到“自定义” |

后端只持久化显式两项；预设是请求/响应语义，不是存储枚举。

## 4. 解析优先级

`RetrievalPolicyResolver`（`retrieval` 包）：`KbQaConfigMapper` + `RetrievalProperties`，返回 `Policy(mode, rerankEnabled)`。

- **KB 非 NULL 字段 > 全局**；两个字段**各自独立回落**（例如只覆盖 rerank，mode 仍跟随全局）。
- 脏值（`retrieval_mode` 非 vector/hybrid）→ 回落全局 + WARN，不阻断检索。
- `RecallService` 使用该策略决定：hybrid 分支、`rerankActive`/候选深度、`RerankService.rerank(..., enabledOverride)`。
- `RerankService` 新重载 `enabledOverride == null` 时与原逻辑逐项一致（原方法委托）。

## 5. 库体检（启发式）

新增配置（仅新增，不改现有四项默认）：

```yaml
app.retrieval:
  hybrid-min-chunks: 50
  hybrid-warn-chunks: 200
```

- 只在**会改变 mode 的写入**（新建 / `retrieval_mode` 值变化）且目标为 `hybrid` 时校验：
  - 片段数 < 50 → **400**：「该知识库仅 N 个片段，混合检索需要至少 50 个，建议用文档型」
  - 50 ≤ N < 200 → 允许，响应 `retrievalWarning`：「片段较少（N 个），混合检索效果可能不稳定」
  - ≥200 → 无提示
- 仅改名称/阈值/其他字段、或读取已有小 hybrid 库：**不报错、不降级**（老库仍可改名）。
- 计数口径：`document_chunk JOIN document` by `kb_id`。
- **依据是启发式**：BM25 需要一定语料量才有统计意义，不是实测结论。

## 6. 接口

- `GET /api/knowledge-bases/{kbId}/qa-config`：原五项 + `retrievalMode`/`rerankEnabled`（可 null）、`preset`（inherit/doc/table/custom）、`effectiveRetrievalMode`/`effectiveRerankEnabled`、`chunkCount`/`hybridMinChunks`/`hybridWarnChunks`/`retrievalWarning`。
- `PUT`：在原有必填项上增加可选 `retrievalMode`/`rerankEnabled`/`preset`；`null` 表示不修改（`preset=inherit` 表示清空两列回全局）。
- 前端：问答配置页新增预设卡片 + 自定义细项 + 体检提示。

## 7. 验收（实测）

| 项 | 结果 |
|---|---|
| 默认 NULL 10 题回归（T01/T04/NA-03/MH-05/SYN-11/D01/P01/NA-01/N10/P05） | **10/10 与 S42 hybrid 基线逐题一致**（mode=HYBRID、threshold、hits 数、passed、refusal） |
| 表格预设（雅思库，364 片段） | 可答 **44/79**、表格 **4/4**、拒答 **19/20**、误伤 0 |
| 文档预设（GPU sidecar 127.0.0.1:8012，fp16） | 可答 **49/79**、拒答 **19/20**（与 Ffix 同口径） |
| 小库（1 片段）选表格型 | **HTTP 400**「该知识库仅 1 个片段，混合检索需要至少 50 个，建议用文档型」 |
| `preset=inherit` | 两列清空为 NULL，`preset=inherit` |
| V13 迁移 | `_s31` V12→V13 成功；全新副本（V7）一次应用 6 个迁移到 V13；再启动 `Current version: 13`（无重复执行） |
| 单测 / 前端 | `mvn test` **319/0**；`npm run build` EXIT 0 |

> 说明：文档预设的 49/79 是在 **GPU sidecar 起着**的条件下测得；sidecar 不可用时按现有熔断退化为纯向量，数字会回到 vector 档（不影响可答性，只是分数略降）。

## 8. 回滚

- 把库的 `retrieval_mode`/`rerank_enabled` 置 NULL（`preset=inherit`）即恢复全局行为；
- 或移除 `RetrievalPolicyResolver` 调用点、重跑既有测试；V13 只加可空列，旧数据无损。