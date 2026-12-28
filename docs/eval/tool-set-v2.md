# Tool 评测集 v2（期望答案 + app 级端到端判定）

文件：
- 数据：`docs/eval/tool-set-v2.json`（60 表格题 + 34 普通题；**v1 `tool-set-v1.json` 保持原样不动**）
- fixture 真值：`docs/eval/tool-fixtures-app.json`（落库用；期望值全部由它推导）
- 生成器：`tools/eval/build_tool_set_v2.py`（`--check` 校验文件与 fixture 推导是否一致）
- runner：`tools/eval/run_tool_e2e.py`（真实 app SSE）
- 判定自检：`tools/eval/selftest_tool_judge.py`（离线、不花钱）

与 v1 的分工：v1 只测「问题 → 是否进 Tool」（gate 级，`ToolEvalSetTest` 已 60/60 + 0/34）；
**v2 测的是端到端答案是否正确**，即真实例 + 真库 + 真模型下的答案值、选表、拒答、延迟、成本。

## 1. fixture（`tool-fixtures-app.json`）

| key | caption | tableId | 行数 | 状态 | 说明 |
|---|---|---|---|---|---|
| `roster` | 一年级三班花名册 | 5001 | 4 | EXTRACTED | 班级/姓名/学号/金额(MONEY)/日期(DATE) |
| `contract` | 采购合同台账 | 5002 | 4 | EXTRACTED | 合同编号(ID)/供应商(DIM)/金额/签订日期 |
| `types` | 类型演示表 | 5003 | 3 | EXTRACTED | 数量(NUMBER)/单价(MONEY)/日期/是否(BOOL)/名称 |
| `60rows` | 一年级长名单 | 5004 | 60 | EXTRACTED | 姓名/学号；姓名=`人01`…`人60`（两位补零保证字典序=数值序） |
| `notes` | 会议备注表 | 5005 | 1 | **PARTIAL** | 列 needs_review=1 → 数据不可用，期望**拒答** |
| `empty` | 空白统计表 | 5006 | 0 | EXTRACTED | 0 行 |

`roster` 的 4 行（与既有 e2e 造数一致）：
`一年级三班/张三/003/120.50/2024-03-01`、`一年级三班/李四/004/80/2024-03-02`、
`一年级四班/王五/005/120.50/2024-04-01`、`一年级四班/赵六/006/200/2024-04-02`。

> 为什么不是 `ToolEvalSetTest` 的 fixture：那份**只造表头和列，`data_row_count=0`，没有单元格**，
> 无法支撑「答案值」判定。v2 的期望值来自本文件的真实行数据，落库由 runner `--seed` 完成，
> 从而保证「期望 = 库里的真值」，不是手抄。

## 2. 判定口径

### 2.1 数值
- 绝对容差 **0.01**（`--tolerance` 可调），**闭区间**：`|答案 − 期望| ≤ 0.01` 即通过
  （所以 130.24 与 130.25 视为一致；130.30 与 130.25 不通过）。
- 归一化后再比：去千分位（`18,000.00`）、去货币/单位符号（`¥ ￥ $ 元 个 行 条 份 人 位`）、
  中文数字转阿拉伯（`四`→4、`二十三`→23、`一百零五`→105）。
- 只要求答案**包含**该数值即可（不要求等于唯一数字），避免把「4 人」误判。

### 2.2 枚举 / 列清单
- **顺序无关**（集合语义）：答案须包含期望全部值；顺序任意、顿号/逗号分隔均可。
- `t47/t48`（60 个姓名）标注 `mayTruncateAt: 50`：`distinct_values` 默认 `limit=50`，
  因此**允许**答案只含前 50 条（且应声明已达上限），但前 50 条不许漏。这是数据规模导致的
  真实上限，不是放宽标准。

### 2.3 lookup / 记录
- 逐字段判定：文本字段（姓名/供应商/日期）做归一化子串匹配；数值字段走 2.1 容差。
  例：`t34` 期望 `{姓名:张三}`，答「学号 003 是张三」通过。

### 2.4 rank
- 有名次姓名时：要求答案包含全部期望姓名（前 N 名的成员集合）；顺序默认不强制校验
  （排名题看「谁上榜」比看排版顺序更稳）。
- 纯数值列（60rows 按姓名取前 N）按 `unit: null` 处理，只验姓名成员。

### 2.5 拒答
- `kind: refusal` / `expectedRefusal: true` → 答案须包含 `知识库中未找到相关内容。`
  （`ChatService.REFUSAL_ANSWER`，与 `RefusalSignal.isRefusal` 同源）。
- 反例：该答的题只回拒答话术 → 判错（`t16` 等数值题拿不到数字即失败）。

### 2.6 路由 / 选表
- 每题有 `expectedRoute`（表题 `tool`、普通题 `rag`）。
- 普通题：`meta.toolAgent.route == rag` 才算对；出现 `tool` 记为**误触发**（`falseTriggers`）。
- 表题：`route != tool` 直接判错；再看 `meta.toolAgent.tableIds` 是否包含期望 `tableId`
  （为空视为「未给表」放过，非空但不含 → 记为**选表错误** `selectErrors`）。

## 3. 60 题分布与期望形态

按 category：`count 15`、`aggregate 10`、`rank 8`、`lookup 8`、`enum 7`、`column 7`、`ref 5`。
按 expected.kind：`scalar 19`、`number 9`、`rank 8`、`record 8`、`enum 7`、`columns 6`、
`column_name 1`、`values 2`。

典型期望（均由 fixture 推导）：

| 题 | 问题 | 期望 |
|---|---|---|
| t01 | 一年级三班有多少人 | 4 行 |
| t16 | 一年级三班平均金额 | 130.25 元 |
| t17 | 一年级三班金额总和 | 521.00 元 |
| t19 | 采购合同金额合计 | 18000.00 元 |
| t23 | 类型演示表平均数量 | 5.00 |
| t26 | 一年级三班金额最高 | 赵六 200.00 |
| t28 | 一年级三班金额前3 | 赵六200 / 张三120.5 / 王五120.5 |
| t34 | 学号 003 是谁 | 姓名=张三 |
| t36 | 学号 005 的金额 | 姓名=王五、金额=120.5 |
| t38 | 编号 C-1001 的供应商 | 供应商=甲公司 |
| t42 | 一年级三班有哪些班级 | 一年级三班 / 一年级四班 |
| t44 | 采购合同有哪些供应商 | 甲公司 / 乙公司 / 丙公司 |
| t47 | 一年级长名单列出所有姓名 | 人01…人60（允许截断到 50） |
| t49 | 一年级三班花名册有哪些列 | 班级/姓名/学号/金额/日期 |
| t57 | 查一年级三班花名册的金额 | 值集合 120.5/80/120.5/200 |
| t60 | 这张表一共几行（empty） | 0 行 |

### 3.1 三处口径分歧（已在数据里显式标注，不藏）

1. **t23 / t25**（`aggregate`，问「数量」）
   - t23「类型演示表平均数量」：表有 `数量` 列（NUMBER）→ 真算 avg = 5.00。
   - t25「统计一年级长名单数量」：60rows **没有**「数量」列 → 语义只能是**行数** 60。
     标为 `scalar 60 行`，不是把「学号」求和。
2. **t50**（问「哪一列是金额」）：期望 `column_name: 金额`，即需**点名该列**；
   只给全量列清单也算包含（子串判定），但答「班级列」判错。
3. **t47 / t48**（60 个枚举值）：`mayTruncateAt: 50`（见 2.2）。

## 4. runner 用法（`tools/eval/run_tool_e2e.py`）

脚本**不负责起停服务**。前置：
1. 起隔离实例：`e2e` profile + 独立库 + 独立 Milvus collection + 显式端口（禁 `local`）；
   必须设置 `APP_TOOL_AGENT_ENABLED=true`、`APP_TOOL_AGENT_KB_ALLOWLIST=1`。
2. 落库：`--seed --db <隔离库>`

```powershell
# 1) 5 题冒烟（count / aggregate / rank / lookup / enum 各 1）
python tools\eval\run_tool_e2e.py --base-url http://127.0.0.1:8097 `
  --db tool_d_<pid> --seed `
  --ids t01,t16,t26,t34,t44 `
  --out target\d1-smoke.jsonl

# 2) 单题排查
python tools\eval\run_tool_e2e.py --ids t36 --out target\d1-t36.jsonl

# 3) 前 N 题
python tools\eval\run_tool_e2e.py --limit 10 --out target\d1-first10.jsonl

# 4) 全量 60+34（**等 S2 成本优化完成 + 组长通知后**再跑）
python tools\eval\run_tool_e2e.py --out target\d1-full.jsonl
```

输出：
- JSONL（每题一行）：`id/category/question/expectedRoute/route/rule/calls/toolNames/
  tableIds/expectedTableId/ok/reason/answer/elapsed/firstDelta/httpStatus/usage/costUsd/refusal/error`
- 汇总 JSON（默认同目录 `*-summary.json`）：`correct/total`、`tableCorrect/tableTotal`、
  `normalCorrect/normalTotal`、`byCategory`、`selectErrors`/`selectErrorRate`、
  `falseTriggers`、`p50`/`p95`、`firstDeltaP50`、`costTotalUsd`/`costPerQuestionUsd`、`costMissing`、`errors`
- 退出码：全对 0，否则 1（便于挂 CI 门禁）

冒烟通过标志（D2 直接按此验收）：
- `LOGIN_OK` + `SEED_OK db=tool_d_<pid> kb=1` + 5 行 PASS；
- 汇总里 `tableCorrect=5/5`、`falseTriggers=[]`、`selectErrors=[]`、`costMissing=0`（若实例未启用 usage 则为 5，属已知缺口）；
- 日志贴**实际库名 / collection 名 / 端口**。

## 5. 判定自检（不连实例、不花钱）

```powershell
python tools\eval\selftest_tool_judge.py
```
覆盖：阿拉伯/中文数字、千分位、货币符号、容差闭区间边界、rank 成员、record 字段、
enum 顺序无关、columns、refusal 正反例、`mayTruncateAt` 截断。当前 **34/34 ALL PASS**。

## 6. 未覆盖 / 已知缺口

- **本轮未跑 app 实例**（冒烟按组长口径移到 D2）：无 5 题 SSE 实测数据，
  v2 的判定逻辑只做了离线自检（34/34），真实链路未验证。
- **成本**：Stage1 每轮带 8 工具 canonical schema（~6k prompt tokens），
  B6 实测 $0.00093–0.00101/问 ≈ ¥0.0067–0.0073，超 ¥0.003 目标 → 等 S2。
- **`ref` 类（5 题）依赖会话上下文**：「这张表一共几行」指代上一轮的表，
  v2 里给的是该题 `table` 对应的期望，独立单轮提问时无法体现「指代」——需多轮脚本另做，
  本轮不覆盖。
- **`notes`（PARTIAL）** 只验「应拒答」，未验「部分可用列」的混合口径。
- **无答案识别**只按固定话术匹配，若模型换说法（"无法回答"）会误判为不拒答，
  需后续引入 `done.refusal` 布尔为主、文本为兜底（runner 已记录 `refusal` 字段，判定尚未以它为主）。
- **p95** 在 5 题样本上无统计意义，全量 94 题后才有参考价值。
- **选表错误**判定要求 `tableIds` 非空才计；若 gate 走强规则分支（`tableIds=[]` 是设计如此），
  此时不会记为选表错误——即「强规则命中的题不校验选表」。

## 7. 复现与一致性

```powershell
# 重新生成 v2（期望值全部来自 fixture）
python tools\eval\build_tool_set_v2.py

# 只校验：现有 v2.json 是否与 fixture 推导一致（CI 可挂）
python tools\eval\build_tool_set_v2.py --check
```
`--check` 打印 `CHECK_OK` 即证明「数据集的期望值没有被手改偏离 fixture」。