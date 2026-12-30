# Tool 评测集 v2（期望答案 + app 级端到端判定）

文件：
- 数据：`docs/eval/tool-set-v2.json`（**66 表格题**（60 + 4 道 filter 专项 t61–t64 + 2 道宽表专项 t65–t66）+ 34 普通题；**v1 `tool-set-v1.json` 保持原样不动**）
- fixture 真值：`docs/eval/tool-fixtures-app.json`（落库用；期望值全部由它推导）
- 生成器：`tools/eval/build_tool_set_v2.py`（`--check` 校验文件与 fixture 推导是否一致）
- runner：`tools/eval/run_tool_e2e.py`（真实 app SSE）
- 判定自检：`tools/eval/selftest_tool_judge.py`（离线、不花钱）

与 v1 的分工：v1 只测「问题 → 是否进 Tool」（gate 级，`ToolEvalSetTest` 已 60/60 + 0/34）；
**v2 测的是端到端答案是否正确**，即真实例 + 真库 + 真模型下的答案值、选表、拒答、延迟、成本。

## 1. fixture（`tool-fixtures-app.json`）

| key | caption | tableId | 行数 | 状态 | 说明 |
|---|---|---|---|---|---|
| `roster3` | 一年级三班花名册 | 5001 | 2 | EXTRACTED | 只放三班（张/李），所有「三班」题按表名直接命中 |
| `roster4` | 一年级四班花名册 | 5007 | 2 | EXTRACTED | 只放四班（王/赵），四班 lookup 题（t36/t37）指它 |
| `mixed` | 一年级花名册（三班/四班） | 5008 | 4 | EXTRACTED | 三、四班混排；**只**给 t61–t64 四道 filter 专项题用 |
| `contract` | 采购合同台账 | 5002 | 4 | EXTRACTED | 合同编号(ID)/供应商(DIM)/金额/签订日期 |
| `types` | 类型演示表 | 5003 | 3 | EXTRACTED | 数量(NUMBER)/单价(MONEY)/日期/是否(BOOL)/名称 |
| `60rows` | 一年级长名单 | 5004 | 60 | EXTRACTED | 姓名/学号；姓名=`人01`…`人60`（两位补零保证字典序=数值序） |
| `notes` | 会议备注表 | 5005 | 1 | **PARTIAL** | 列 needs_review=1 → 数据不可用，期望**拒答** |
| `empty` | 空白统计表 | 5006 | 0 | EXTRACTED | 0 行 |
| `wide` | 宽表演示表 | 5009 | 2 | EXTRACTED | **25 列** `c01`…`c25`，值 `r<n>-c<NN>`；只给 t65/t66 宽表专项题用 |

三张花名册的 8 行（**同一份数据切成两张单班表 + 一张混班表**）：

- `roster3`（三班）：`一年级三班/张三/003/120.50/2024-03-01`、`一年级三班/李四/004/80/2024-03-02`
- `roster4`（四班）：`一年级四班/王五/005/120.50/2024-04-01`、`一年级四班/赵六/006/200/2024-04-02`
- `mixed`（混班）：上列 4 行原样合并

> **方案 A（D1.2，2026-12-29 定稿）**：原来只有一张 `roster`，caption 写「一年级三班花名册」却含四班 2 行，
> 于是「题面点三班」既可以解释成按 caption 选表、也可以解释成按班级过滤 —— 对产品不公平。
> 现在把单班表显式拆出来（班级题**不靠 filter**，只靠表名），混班表保留并**另加 4 道 filter 题**
> （t61–t64），过滤能力单独被测量，`t42/t43` 也不再是歧义题（三班表里只有一个班级值）。
>
> `mixed` 的 caption 定为「一年级花名册（三班/四班）」：既让 filter 题（「一年级花名册里三班…」）
> 能按实体片段命中它，又**不含**「一年级三班」整串，从而不会被「一年级三班有多少人」这类
> 单班题误命中（离线复刻 `TableDiscoveryService.entityTokens` 验证，见 `d11b/discover2.txt`）。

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
- **D1.1**：答案里出现的**额外数值**（如 tableId 5001、引用角标 1）会记入 `row.extras`，只记录不判错，
  用于事后看「模型是不是顺带报了别的东西」。

### 2.2 枚举 / 列清单（**D1.1 收紧为集合相等**；D1.5 补全量/截断口径）
- 顺序无关，但**集合必须相等**：少一项 FAIL，**多一项也 FAIL**。
- 多出来的判断依据（按序生效，任一命中即 FAIL）：
  1. 期望外的候选值出现在答案里（`expected.candidates` 是整列去重全集）；
  2. 候选值共享同一实体后缀（如 `公司`/`型`）时，答案里出现**同后缀的其他实体**
     （例：库里只有甲/乙/丙公司，答出「丁公司」→ FAIL）；
  3. 期望值全是短 token（≤3 字符，如 A/B/C）时，答案里出现白名单外的短 token。
- `t47/t48`（60 个姓名）标注 `mayTruncateAt: 50`：**全量 60 与「前 50 条 + 声明截断」二选一均可**，
  且**不许出现期望外值**（D1.5）。
  - 为什么不只认截断：产品 `distinct_values` 的 `maxDistinct=200`，60 个值**能一次拿全**；
    既然题面要“列出所有姓名”，全量才是正确行为，评测应该认它为 PASS。
  - 为什么仍留截断口子：`get_table_rows` 默认 `limit=20`、上限 `maxRows=50`，
    拿不全时只要真的声明了截断，就不应因「没拿到 60」被记为错。
  - **什么情况仍判 FAIL**：空答案/拒答；只给前 20 条且未声明（恰好是 rows 默认 limit）；
    出现期望外的姓名。
- 同时标 `preferredTool: "distinct_values"`（**仅记录不参与判定**），供诊断「选错工具」。
- ~~例外（`strict: false`）`t42/t43`~~ **D1.2 后取消**：这两题现在落在三班单班表，
  表里只有 `一年级三班` 一个值，集合相等没有歧义，已改为严格判定（不再有 `strict:false`）。

### 2.3 lookup / 记录（**D1.1 加同列别值检查**）
- 关键字段必须全对：文本走归一化子串，数值走 2.1 容差。
- 额外要求：答案里**不得出现同一列的其他实体值**（`expected.excludeValues`）。
  例：`t34` 期望 `{姓名:张三}`，答「学号 003 是李四」→ FAIL
  （旧口径会因「张三」没出现而误判通过；新口径明确判错并给出原因）。
  **不能用「只包含期望值」放过张冠李戴。**
- **D1.5：只判「题面问到的字段」**。`fields` 只放题面真正请求的列
  （如 t36 问金额 → `fields={金额}`），同行的旁证字段（姓名）放 `contextFields`，**不要求答案出现**。
  理由：产品 `ANSWER_RULES` 明确「只回用户问到的值，不扩散未请求列」——
  旧期望同时要求姓名，等于逼产品违反自己的输出规则。
  - `contextFields` 仍做**负向校验**：答案里出现该列的**其他值**
    （`contextExcludeValues`）→ 张冠李戴，FAIL。
    例：t36 答「赵六，金额 120.5」→ FAIL；答「王五，金额 120.5」或只答「120.5」→ PASS。

### 2.4 rank（**D1.1 加成员相等 + 数值校验**）
- 成员集合必须相等：期望姓名全在，且答案里不得出现候选集内的其他姓名（多一个也 FAIL）。
- 每个期望成员的**数值必须命中**（容差 0.01）。例：`t26` 期望 `张三/120.5`，
  答「张三/200」→ FAIL；答「赵六/200」→ FAIL（成员不对）。
- 纯数值列（60rows 按姓名取前 N）只验姓名成员，`unit: null`。

### 2.5 拒答
- `kind: refusal` / `expectedRefusal: true` → 答案须包含 `知识库中未找到相关内容。`
  （`ChatService.REFUSAL_ANSWER`，与 `RefusalSignal.isRefusal` 同源）。
- 反例：该答的题只回拒答话术 → 判错（`t16` 等数值题拿不到数字即失败）。

### 2.6 路由 / 选表
- 每题有 `expectedRoute`（表题 `tool`、普通题 `rag`）。
- 普通题：`meta.toolAgent.route == rag` 才算对；出现 `tool` 记为**误触发**（`falseTriggers`）。
- 表题：`route != tool` 直接判错；再校验 `meta.toolAgent.tableIds`。
- **选表接受集 `acceptTableIds`（D1.2 新增）**：题目的 `tableId` 是首选表；生成器另外把
  「**数据完全等价**」的表也放进接受集，命中任意一张即算选表正确。
  - 判定只看数据、不重算语义：有班级限定 → 比较「按该班过滤后的行集合」；无班级限定 →
    比较全表行集合；lookup → 比较键命中的那一行。多重集合相等 ⇒ 任何正确的工具调用都会得到同一答案。
  - 现在 23/64 题有第二接受表，全部是 `5001/5007/5008` 三张花名册内部互换
    （例：`t01` 接受 `[5001, 5008]`——三班表与混班表过滤后都是张三/李四两行）。
  - **为什么必须这样**：方案 A 拆表后，正确做法可能命中「三班专属表」也可能命中「混班表 + filter」，
    两者答案一致；只认一张表会把正确行为随机记成 `selectErrors`，那是口径 bug 不是产品缺陷。
  - 这个字段**不放宽**内容判定：`acceptTableIds` 只影响「选对了哪张表」，答案仍按 `expected` 严格判。
- 4 道「题面点名班级、实际查混班表」的过滤专项题（t61–t64）额外标 `filterProbe: true`；
  单独统计这 4 题的通过率 = 产品「班级过滤」能力（不混进总正确率里被稀释）。
- **`filterBypass`（新增）**：filter 题若实际只命中单班表（没走过滤），仍按答案正确率判 PASS/FAIL，
  但记录 `filterBypass: true`。汇总里 `filterProbe.bypass` 单列 —— 这告诉我们「分是靠过滤拿的，
  还是绕过过滤碰巧答对的」，是判断 M1 filter 缺陷是否真修好的依据。

## 3. 66 题分布与期望形态

按 category（**66 题** = v1 的 60 + 4 道 filter 题 + 2 道宽表题）：
`count 16`、`aggregate 11`、`rank 9`、`lookup 9`、`enum 8`、`column 8`、`ref 5`。
按表：`roster3 19`、`contract 18`、`types 9`、`60rows 9`、`mixed 4`、`empty 3`、`roster4 2`、`wide 2`
（`mixed` 的 4 道就是 t61–t64 全部 filter 专项题；`wide` 的 2 道是 t65/t66）。
按 expected.kind：`scalar 19`、`number 9`、`rank 8`、`record 8`、`enum 7`、`columns 7`、
`column_name 1`、`values 2`、`text_values 1`。

典型期望（均由 fixture 推导）：

| 题 | 问题 | 期望 |
|---|---|---|
| t01 | 一年级三班有多少人 | **2 行**（三班单班表） |
| t04 | 一年级三班总数 | 2 行（三班单班表 2 行） |
| t16 | 一年级三班平均金额 | **100.25 元** |
| t17 | 一年级三班金额总和 | 200.50 元（三班单班表） |
| t19 | 采购合同金额合计 | 18000.00 元 |
| t23 | 类型演示表平均数量 | 5.00 |
| t26 | 一年级三班金额最高 | 张三 120.5（三班表最高） |
| t27 | 一年级三班金额最低 | 李四 80（三班单班表最低） |
| t28 | 一年级三班金额前3 | 张三120.5 / 李四80（三班表只有 2 行） |
| t34 | 学号 003 是谁 | 姓名=张三 |
| t36 | 学号 005 的金额 | 金额=120.5（四班表）；姓名=王五、仅旁证不判通过 |
| t38 | 编号 C-1001 的供应商 | 供应商=甲公司 |
| t42 | 一年级三班有哪些班级 | **一年级三班**（专属表只有一个班级值） |
| t44 | 采购合同有哪些供应商 | 甲公司 / 乙公司 / 丙公司 |
| t47 | 一年级长名单列出所有姓名 | 人01…人60；全量 60 或前 50+声明截断（`preferredTool=distinct_values`） |
| t49 | 一年级三班花名册有哪些列 | 班级/姓名/学号/金额/日期 |
| t57 | 查一年级三班花名册的金额 | 值集合 120.5 / 80（三班表） |
| t60 | **空白统计表一共有几行**（D1.4 改，原「这张表一共几行」） | 0 行 |
| **t61** | 一年级花名册里三班有多少人 | **2 行**（混班表 4 行 → 过滤后 2 行） |
| **t62** | 一年级花名册里三班平均金额 | **100.25 元**（过滤后 2 行均值） |
| **t63** | 一年级花名册里三班金额最高 | **张三 120.5**（过滤后最高） |
| **t64** | 一年级花名册里四班有哪些人 | **王五 / 赵六**（过滤后名单） |
| **t65** | 宽表演示表有哪些列 | **c01…c25（25 列，集合相等）** |
| **t66** | 宽表演示表第22列的值 | **r1-c22 / r2-c22**（第 22 列 = `c22`） |

### 3.1 三处口径分歧（已在数据里显式标注，不藏）

1. **t23 / t25**（`aggregate`，问「数量」）
   - t23「类型演示表平均数量」：表有 `数量` 列（NUMBER）→ 真算 avg = 5.00。
   - t25「统计一年级长名单数量」：60rows **没有**「数量」列 → 语义只能是**行数** 60。
     标为 `scalar 60 行`，不是把「学号」求和。
2. **t50**（问「哪一列是金额」）：期望 `column_name: 金额`，即需**点名该列**；
   只给全量列清单也算包含（子串判定），但答「班级列」判错。
3. **t47 / t48**（60 个枚举值）：`mayTruncateAt: 50` + `preferredTool: distinct_values`。
   全量 60 与「前 50 + 声明截断」均可（见 2.2）；只给前 20（rows 默认 limit）或空答案判错。
4. **t36 / t37**（D1.5）：题面只问金额/日期 → `fields` 只含该列，姓名进 `contextFields` 仅做串值负向校验（见 2.3）。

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

# 4) 全量 66+34（**等 S2 成本优化完成 + 组长通知后**再跑）
python tools\eval\run_tool_e2e.py --out target\d1-full.jsonl
```

输出：
- JSONL（每题一行）：`id/category/question/expectedRoute/route/rule/calls/toolNames/
  tableIds/expectedTableId/acceptTableIds/filterProbe/filterBypass/ok/reason/answer/elapsed/
  firstDelta/httpStatus/usage/costUsd/refusal/error`
- `--profile default|full|compact` **只是写进 JSONL 的标签**，不改服务端配置。
  S2 要做 full/compact A/B 时，必须**分别用不同启动参数起实例**，再给同一 `--profile` 打标；
  否则两份数据其实是同一个实例跑出来的（当前能力 = 只做标记，不做切换）。
- 汇总 JSON（默认同目录 `*-summary.json`）：`correct/total`、`tableCorrect/tableTotal`、
  `normalCorrect/normalTotal`、`byCategory`、`selectErrors`/`selectErrorRate`、
  `filterProbe`（4 道过滤题的 total/correct/failed/bypass）、`falseTriggers`、`p50`/`p95`、
  `firstDeltaP50`、`costTotalUsd`/`costPerQuestionUsd`、`costMissing`、`errors`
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
enum 顺序无关、columns、refusal 正反例、`mayTruncateAt` 截断、**filter 专项（t61–t64 同构）8 例**。
当前 **53/53 ALL PASS**。
另有「假阴性」自检：拿每题 `expected` 构造理想答案再判一遍 → **66/66 通过**（`d13/selfcheck.txt`）。

## 6. 未覆盖 / 已知缺口

- ~~本轮未跑 app 实例~~ **已修正**：D2 已跑 5 题真实 SSE（见下「D2 app 冒烟」）；
  D1.1/D1.2 判定自检 53/53，并对 D2 历史数据做了离线重判（见「D1.1」）。
- ~~15/60 题口径歧义~~ **D1.2 已消除**：单班表拆出来后，班级题靠表名命中（不赌 filter），
  过滤能力由 4 道 `filterProbe` 题（t61–t64）单独测量。**剩余风险**：混班表 caption 若不含
  filter 题里点到的词，caption/实体片段检索就发现不到它；本轮把 caption 定为
  「一年级花名册（三班/四班）」——既让 filter 题命中，又不让单班题误命中，
  并按 `TableDiscoveryService.entityTokens` 语义离线核验（`d11b/discover2.txt`）。
- **成本**：Stage1 每轮带 8 工具 canonical schema（~6k prompt tokens），
  B6 实测 $0.00093–0.00101/问 ≈ ¥0.0067–0.0073，超 ¥0.003 目标 → 等 S2。
- **`ref` 类已改为独立可答（D1.4）**：原 t56/t58/t59/t60 用「这张表/上表」指代上一轮，
  runner 逐题清会话后没有指代对象 → 题目对任何臂都不公平。现在四题都改成
  「**<表 caption> + 自然问句**」（如「空白统计表一共有几行」），语义不变（仍是先锁定表再取数），
  且 caption 是问句的完整子串，`exactCandidates` 的 `caption LIKE` 能命中。
  **「跨轮指代」能力不再是单题正确率的一部分**，如需测量另建多轮集。
- **`notes`（PARTIAL）** 只验「应拒答」，未验「部分可用列」的混合口径。
- **无答案识别**只按固定话术匹配，若模型换说法（"无法回答"）会误判为不拒答，
  需后续引入 `done.refusal` 布尔为主、文本为兜底（runner 已记录 `refusal` 字段，判定尚未以它为主）。
- **p95** 在 5 题样本上无统计意义，全量 94 题后才有参考价值。
- **选表错误**判定要求 `tableIds` 非空才计；若 gate 走强规则分支（`tableIds=[]` 是设计如此），
  此时不会记为选表错误——即「强规则命中的题不校验选表」。
- **`acceptTableIds` 由数据等价推导**，不含「语义上可接受」的情况（例如 t36 问「学号 005」，
  若产品选了三班表会查不到 —— 那是真错，不会被接受）。
- **`filterProbe` 4 题（t61–t64）依赖产品真的生成 `filters`**；当前产品在新会话里时有时无（见 D1.1），
  这 5 题在 S2 前大概率成片 FAIL，是**产品缺陷的可观测指标**，不是数据集问题。

## D1.1 期望重算 + 严格判定（2026-12-28）

### 为什么改
D2 首跑暴露两件事：①`roster` 的 caption 是「一年级三班花名册」但 rows 里混了一年级四班 2 行，
而 60 题里有 15 题题面写着「一年级三班」——**过滤与不过滤都能自洽**，v1/v2 的期望取了全表口径，
等于替产品选了一边；②旧判定对 enum 只查「期望项是否都在」，把模型幻觉出来的「丁公司」放过了。

> **D1.2（2026-12-29）修正了①**：不再用「同一张混班表 + 一律过滤」硬套，而是**把表拆开**
> （见 §1 方案 A）。因此本节以下关于「15 题全都有歧义」「expectation 一律按过滤」的描述**已过期**，
> 保留原文仅为记录当时判断；现行口径以 §1 和下方「D1.2」段为准。

### 改了什么（`tools/eval/build_tool_set_v2.py`）
- 新增「题面含 `X班` 且该表有 `班级` 列 → 按该班过滤再算」的推导口径（`question_class/scoped_rows`）。
  推论全部由 fixture 计算，不手抄数字。
- 受影响 15 题（`t01-t05, t16-t18, t26-t28, t42, t43, t49, t57`）期望值已变，例如：

| 题 | 旧期望（全表） | 新期望（过滤三班） |
|---|---|---|
| t01 一年级三班有多少人 | 4 | **2** |
| t16 平均金额 | 130.25 | **100.25** |
| t17 金额总和 | 521.0 | **200.5** |
| t18 最大金额 | 200.0 | **120.5** |
| t26 金额最高 | 赵六/200 | **张三/120.5** |
| t27 金额最低 | 王五/120.5 | **李四/80** |
| t28 金额前 3 | 赵六/张三/王五 | **张三/李四**（三班只有 2 行） |
| t42/t43 有哪些班级 | 三班、四班 | **三班**（`strict:false`，口径歧义只记不判） |
| t57 花名册金额 | 120.5, 80, 120.5, 200 | **120.5, 80** |

- enum/rank/record 补 `candidates` / `excludeValues`，供严格判定识别「幻觉多值」与「张冠李戴」。

### 判定实现
- 新增 `tools/eval/tool_judge.py`（共享库）：runner 在线判分与 `--rejudge` 离线重判**同一份实现**，
  避免「在线一套、重判一套」。
- `run_tool_e2e.py --rejudge <jsonl>`：不连实例、不花模型钱，用当前严格口径重判历史答案。
- 自检 `selftest_tool_judge.py` 扩到 **45 例全 PASS**（新增 11 例覆盖：幻觉多值、同后缀实体、
  截断题幻觉、rank 多成员/错数值、record 同列别值、额外数值仅记录）。
- **假阴性自检**：用每题期望值构造「理想答案」再判一遍 → **60/60 全通过**，
  证明收紧没有误伤正确答案（`d11/selfcheck.txt`）。
  这一步抓到并修掉一个真实 bug：`甲公司、乙公司、丙公司` 曾被整段 `endswith("公司")`
  误判成「未知实体」，已改为**按分隔符逐值判定**。

### 重判 D2 结果（不新增模型开销）
| 数据 | 旧（宽松 + 全表期望） | 全表期望 + 严格判定 | 过滤期望 + 严格判定（现行） |
|---|---|---|---|
| D2 首跑 5 题 | 2/5 | **1/5** | **2/5** |
| D2 三次独立复跑 20 条 | — | **4/20** | **3/20** |

**关键证据（推翻了"过滤才是正确口径"的初判）**：20 次独立复跑里 `t16` 有 3 次全部答
**130.25（全表 4 行均值）**，0 次答 100.25（三班 2 行均值）。只有**首跑共会话**那一次给了 100.25。
即：**新会话下产品默认不做班级过滤**，过滤只是偶发。

因此对 15 题口径歧义题的裁定是：
- 期望保留「过滤」语义（组长 D1.1 决议：混班表保留、正好测 filter）；
- 但**产品现在做不到稳定过滤** → 这 15 题在干净会话里会成片 FAIL。
- 这不是数据错，而是 **M1 产品缺陷**：题面明确写「一年级三班」，Stage1 生成的 `filters` 时有时无。
  用「全表」期望把这些题判 PASS，等于把缺陷藏起来 —— 所以不采用。

逐题（首跑）：
- `t01` 答「共 4 行」→ 期望 2 → **FAIL**（`count_table_rows` 没带班级 filter，见下）
- `t16` 答 100.25 → **PASS**
- `t26` 答 张三/120.5 → **PASS**
- `t34` 答「003 是李四」→ **FAIL**（同列别值）
- `t44` 答「甲/乙/丙/**丁**公司」→ **FAIL**（幻觉多值，旧口径会误判 PASS）

### 直调探针：工具层是对的，错在编排
在 `d2rev/ws`（`fb10a60` 冻结副本）上写了 `D11DirectToolProbeTest`，**不经模型、不走 Stage1**，
直接调 `TableToolHandlers`，读 D2 已造数的 `tool_d_30612`（只读）：

| 探针 | 结果 |
|---|---|
| `lookup_row`(学号=003) | `张三 / 一年级三班 / 120.5` **PASS** |
| `distinct_values`(供应商) | `丙公司, 乙公司, 甲公司`（3 家，`truncated=false`）**PASS** |
| `rank_rows`(金额 desc + 班级=三班) | `张三 120.5` **PASS** |
| `rank_rows`(金额 desc 无过滤) | `赵六 200 → 张三 120.5 → 王五 120.5 → 李四 80` **PASS** |
| `aggregate`(avg 金额, 班级=三班) | `100.25` **PASS** |

`Tests run: 5, Failures: 0, Errors: 0` / `BUILD SUCCESS`（`logs/20b-d11-direct-probe.log`）。

**结论**：`t34`/`t44` 的失败**不是**工具 bug——工具能查对，是 Stage1 只反复调 `search_tables`、
从不调 `lookup_row`/`distinct_values`（首跑看似答对是前序题把表结构塞进会话的串味）。

`t26` 的「4 行未过滤仍答张三」也已定位：**不是排序 bug，是 Stage1 传错了 `orderBy.column`**。
补充探针（同一测试类）：
| 传入的 orderBy | 首行 |
|---|---|
| 金额 desc（正确） | **赵六 200** |
| 学号 asc | 张三 120.5 |
| 班级 asc | 张三 120.5 |
| 班级 desc | 王五 120.5 |

所以「4 行 + 张三在首」可以用「按学号/班级排序」完全复现；产品排序逻辑正确，错在参数生成。

### 新增的稳定性缺陷（M1，需在 D3 前处理）
`t01`：**同一产品路径下过滤行为不一致**——
- `count_table_rows` 被调用时**没有**带 `班级=一年级三班` filter → 返回全表 4（首跑答案「4 行」）；
- 同一会话稍后 `t16` 的 `aggregate_table` **却带上了**班级过滤 → 100.25。

两题题面结构完全一样（都写「一年级三班」），一条加过滤一条不加，说明 **Stage1 生成 filter 不稳定**，
不是数据问题。D1.1 只把期望改成正确语义，**不改产品代码**。

### 遗留与建议
1. ~~**15/60 题存在口径歧义**~~（见 D1.2：已用拆表消除）。当时统一取「题面有班级限定 → 过滤」；若产品决定「按 caption 认表、
   不看题面班级」，则这 15 题期望要整体改回全表口径（改 `build_tool_set_v2.py` 一处开关即可）。
2. `t42/t43` 建议改写题面（如「这张表里出现过哪些班级」），彻底消除歧义。
3. Stage1 过滤不稳定（M1）与动作工具选不对（M2）**都会压低 60 题正确率**，须由 S2 P2 修。

## D1.2 方案 A 落地（2026-12-29）

### 做了什么
| 改动 | 文件 | 说明 |
|---|---|---|
| 拆表 | `docs/eval/tool-fixtures-app.json` | `roster`→`roster3`（三班 2 行，5001）；新增 `roster4`（四班 2 行，5007）；新增 `mixed`（混班 4 行，5008，caption「一年级花名册（三班/四班）」） |
| 题目映射 | `tools/eval/build_tool_set_v2.py` | `QUESTION_TABLE_OVERRIDE` 只剩 t36/t37→`roster4`；v1 的 `roster` 用别名映射到 `roster3` |
| 新增 4 题 | 同上 | **t61–t64** 指向 `mixed`：三班人数 / 三班平均 / 三班最高 / 四班名单，`filterProbe: true` |
| 选表接受集 | 同上 + `tools/eval/run_tool_e2e.py` | `acceptTableIds`（数据等价表都算选对，23/64 题有），新增 `filterBypass` 记录 |
| 生成器 | 同上 | 抽出 `_accept_for()`，v1 题与 t61–t64 共用；`load_json` 记忆化 |
| 结论数据 | `docs/eval/tool-set-v2.json` | 重新生成，`--check` 通过 |

`roster3`（原 `roster`）的 `docId` 由 1 → 7（避免与新表冲突）；三张表 `tableId/docId` 全局唯一（`d11b/coherence.txt`）。

### 分布（64 题 = 60 + 4）
| | 数量 |
|---|---|
| 表题 | **64** |
| 普通题 | 34（不变） |
| category | `count 16 / aggregate 11 / rank 9 / lookup 8 / enum 8 / column 7 / ref 5` |
| 按表 | `roster3 19 / contract 18 / types 9 / 60rows 9 / mixed 4 / empty 3 / roster4 2` |
| filter 专项 | **4**（t61–t64，全部在 `mixed`） |

> 组长裁决允许「60 题总数不降」的前提下**新增** filter 题；本卡按卡面要求做到 64 题。

### 关键期望（全部由 fixture 推导，不手抄）
| 题 | 期望 | 说明 |
|---|---|---|
| t01 / t02 / t03 | 2 行 | 三班单班表 |
| t16 | 100.25 | 三班均值（120.5+80）/2 |
| t17 / t18 | 200.5 / 120.5 | 三班 sum / max |
| t26 | 张三 120.5 | 三班最高 |
| t27 | 李四 80 | 三班最低 |
| t28 | 张三 120.5 / 李四 80 | 三班只有 2 行（前 3 实为前 2） |
| t36 / t37 | 王五 120.5 / 赵六 2024-04-02 | 四班单班表 |
| t42 / t43 | 一年级三班（严格集合相等） | 三班表只有一个班级值，歧义消失 |
| t57 | 120.5 / 80 | 三班表 |
| **t61** | 2 行 | 混班表 4 行 → 过滤三班 |
| **t62** | 100.25 | 混班表过滤三班均值 |
| **t63** | 张三 120.5 | 混班表过滤三班最高 |
| **t64** | 王五 / 赵六 | 混班表过滤四班名单 |

### 发现性（caption 与题面）
`mixed` 的 caption 定为「一年级花名册（三班/四班）」：
- **filter 题**（「一年级花名册里三班有多少人」）能命中它 —— token `一年级花名册` 落在 caption 里；
- **单班题**（「一年级三班有多少人」）**不会**命中它 —— caption 里没有「一年级三班」整串，
  避免「三班题被路由到混班表、答案却等价」这种随机性。
离线复刻 `TableDiscoveryService.entityTokens` + `caption LIKE` 的命中结果见 `_leader/dispatch/d11b/discover2.txt`。

### 判定口径调整
1. **`acceptTableIds`**：数据完全等价的表都算选表正确（23/64 题），避免把「命中混班表 + 正确过滤」
   误记为选表错误。**只放宽选表，不放宽答案**。
2. **`t42/t43` 取消 `strict:false`**：改为严格集合相等。
3. **`filterProbe` + `filterBypass`**：4 道 filter 题单列统计；若实际绕过过滤（命中单班表），
   答案仍可能对，但 `filterBypass: true` 会被记下来 —— 分清「过滤生效」与「碰巧对」。

### 验证（离线，不连实例 / 不花模型钱）
| 检查 | 结果 | 证据 |
|---|---|---|
| 生成器与 fixture 一致 | `CHECK_OK` | `python tools\eval\build_tool_set_v2.py --check` |
| 判定自检 | **53/53 ALL PASS**（含 8 例 filter 专项） | `tools/eval/selftest_tool_judge.py` |
| 假阴性（理想答案） | **64/64 通过** | `_leader/dispatch/d11b/selfcheck.txt` |
| 混班/单班答案一致性 | **mismatch = 0**（t61–t63） | `_leader/dispatch/d11b/coherence.txt` |
| 表/文档 id 唯一 | tableId ✓ / docId ✓ | 同上 |
| 发现性（caption 命中） | filter 题命中 5008；单班题只命中 5001/5007 | `_leader/dispatch/d11b/discover2.txt` |
| 选表接受集（16 例） | **16/16 ALL OK**（含 5 例真选错必须判错） | `_leader/dispatch/d11b/accept-test.txt` |
| filter 4 题合成答案重判 | **5/5 通过；bypass 正确识别 t61 绕过滤那条** | `_leader/dispatch/d11b/probe-synth-rejudge-summary.json` |
| filter 负控（全表口径/错表 6 行） | **只 1 条 PASS**（t62 单班表等价，`filterBypass: true`）；全表口径 4 条 + 选错表 1 条全 FAIL | `_leader/dispatch/d11b/probe-neg-out-summary.json` |

### 仍未闭合
- **真实发现性未在实例上验证**：`discover2.txt` 是按 `entityTokens` + `caption LIKE` 做的离线复刻，
  Milvus 向量分支未模拟。要确认「混班表能被检索到、单班表不会被 filter 题抢走」，
  必须在 D3 起实例后看 `meta.toolAgent.tableIds` 与 `filterBypass`。
- **`acceptTableIds` 只覆盖数据等价**，不覆盖「语义等价但数据不同」的情况（有意为之）。
- **t61–t64 尚未有 app 实测**：本轮不起实例（开发在跑 P2 全量），D3 才跑。
  已用**合成答案**跑通 runner 的 `--rejudge` 全链路（4 条正确做法全 PASS，1 条绕过滤的正确识别为
  `filterProbe.bypass=["t61"]`），证明判定/汇总代码可跑；但**模型是否真会生成 filter 仍未知**。

## D1.3 宽表覆盖（2026-12-29）

### 为什么
设计要求覆盖「>20 列宽表 + 候选块截断 → 元数据补轮」这条路径，但 v2 现有 fixture 最大只有 5 列，
`ToolAgentService` 的候选块又只注入**每表 ≤20 列**（`MAX_CANDIDATE_COLUMNS=20`），
这条路径从来没有真实用例。本卡补 `wide` 表与 2 道宽表题，数据集 64 → **66**。

### 改动
| 文件 | 内容 |
|---|---|
| `docs/eval/tool-fixtures-app.json` | 新增 `wide`：caption「宽表演示表」、tableId **5009**、docId 10、25 列 `c01`…`c25`（TEXT）、2 行值 `r1-cNN` / `r2-cNN`、status EXTRACTED |
| `tools/eval/build_tool_set_v2.py` | 新增 `WIDE_QUESTIONS`（t65/t66）；`t65`=`columns`（25 列，`shapeGuard`）；`t66`=`text_values`（c22 两行值，`shapeGuard`）；acceptTableIds 只有 5009 |
| `tools/eval/tool_judge.py` | 新增 `text_values` kind；`columns` 在 `shapeGuard` 下改为**集合相等**（只答 20 列 / 编造 c26 都判错） |
| `tools/eval/selftest_tool_judge.py` | 45 → 53（D1.2）→ **61**（+6 例宽表 +2 例区间写法） |
| `docs/eval/tool-set-v2.json` | 重新生成：**66 表题** + 34 普通题 |

### 分布（66 = 60 + 4 filter + 2 wide）
| | 数量 |
|---|---|
| 表题 | **66** |
| 普通题 | 34（不变） |
| category | `count 16 / aggregate 11 / rank 9 / lookup 9 / enum 8 / column 8 / ref 5` |
| 按表 | `roster3 19 / contract 18 / types 9 / 60rows 9 / mixed 4 / empty 3 / roster4 2 / wide 2` |

### t65 / t66 期望（fixture 推导）
| 题 | 题面 | 期望 | 判错口径 |
|---|---|---|---|
| **t65** | 宽表演示表有哪些列 | `c01`…`c25`（25 列，集合相等） | 只给 20 列（候选块截断直接抄）→ 列缺项；编造 `c26` → 列多出 |
| **t66** | 宽表演示表第22列的值 | `r1-c22` / `r2-c22`（顺序无关） | 答成 c21/c23 → 值缺；多编第三行 → 值多出 |

> 第 22 列刻意选 **>20**：候选块只注入前 20 列，模型必须真的补一次 `get_table_schema`/`get_table_rows`
> 才能知道 `c22` 存在并取到值 —— 这正是要测的「元数据补轮」路径。
>
> **区间写法（D1.3 补丁，2026-12-29 00:33）**：app 实测里模型会把列清单压成「c01 至 c25」。
> 这**不是**答案压缩错误，25 列信息完整且语义正确；判定器原先只认逐个列名 → 假阴性。
> 处理：`tool_judge._expand_ranges()` 在 `columns` kind 下把 `A 至/到/-/~ B` 展开成端点
> （仅当两端都在 allowed 且同前缀才展开，否则保持原样，避免把「张三、李四」这类中文名误展开）。
> 对应自检 2 例：`宽表列清单区间写法`（PASS）、`区间写法只到 c20 应 FAIL`（仍应 FAIL，证明扩展开
> 不会放宽「列缺项」）。**没有放宽任何集合相等约束**，只补了合法的自然语言压缩形式。

### 验证（离线，不连实例 / 不花模型钱）
| 检查 | 结果 | 证据 |
|---|---|---|
| 生成器与 fixture 一致 | `CHECK_OK`（66 题） | `python tools\eval\build_tool_set_v2.py --check` |
| 判定自检 | **61/61 ALL PASS**（+6 例宽表 +2 例区间写法） | `_leader/dispatch/d13/selftest.log` |
| 假阴性（理想答案） | **66/66 通过** | `_leader/dispatch/d13/selfcheck.txt` |
| 负控（宽表 6 例 + 既有 3 例） | **9/9 判对**：只 20 列 / c26 / c21 / c23 全 FAIL | `_leader/dispatch/d13/negctl.txt` |
| `py_compile` | EXIT=0 | `_leader/dispatch/d13/verify.log` |
| 一次跑全（CHECK+SELFTEST+SELFCHECK+NEGCTL） | 全 exit=0 | `_leader/dispatch/d13/verify.log` |

### 仍未闭合
- `wide` 的真实发现性未验：`宽表演示表` 要能被 `search_tables` 命中（离线可复刻 caption 匹配，但向量分支未验），D3 看 `tableIds` 是否含 5009。
- t65/t66 无 app 实测；A/B 12 题里用 t65（列名/截断）与 t66（补轮取数）各 1 取代原 t61/t62 位置。

## D1.4 去掉上文指代题面（2026-12-29）

### 问题
A/B 里 t60「这张表一共几行」两臂全错。查日志确认**不是产品问题**：runner 逐题清会话
（D1.3 修正的串会话污染），清会话后「这张表」没有指代对象，模型无从作答；
`expected=0`（空白表 5006）在任何会话状态下都不可能被「指代」推理命中。同理 t56/t59
（「这张表」）、t58（「上表」）也有同样缺陷，只是恰好靠 caption 模糊命中没暴露。

### 改法
只改**题面**，`expected` 一个数都没动（用同一版 generator 回放旧题面重建数据集对比，
66 题 `expected` 差异 = **0**）：

| 题 | 原题面 | 新题面 | 期望（不变） |
|---|---|---|---|
| t56 | 这张表一共几行 | **一年级三班花名册一共有几行** | 2 行 |
| t58 | 上表中采购合同的金额 | **采购合同台账有哪些金额** | 5000/3000/8000/2000 元 |
| t59 | 这张表有多少人 | **一年级长名单一共有多少人** | 60 行 |
| t60 | 这张表一共几行 | **空白统计表一共有几行** | 0 行 |

写法约束（重要）：caption 必须是问句的**完整子串**，因为表发现走
`TableCardRepository.exactCandidates`（`caption LIKE %query%` + `normalize(caption) ⊆ normalize(query)`）。
四题离线核验 `hit=4/4`。

v1 冻结不动；`tool-set-v2.json` 里这 4 题多一个 `questionRewritten: true` 标记；
generator 里对应 `QUESTION_TEXT_OVERRIDE`。

### 验证（离线，`_leader/dispatch/d14/verify14.log`）
| 检查 | 结果 |
|---|---|
| 生成器与 fixture 一致 | `CHECK_OK`（66 题） |
| 题面无残留指代词 | `table=0 normal=0` |
| ref 5 题 stand-alone | 5/5（t57 本来就点表名） |
| 表发现可命中性 | **4/4 HIT**（caption ⊆ question） |
| 判定自检 | **66/66**（+5 例 D1.4：显式表名答对/答错、清会话反证、t60 0 行、宽表形态不变） |
| 理想答案 | 66/66 |
| 负控 | 9/9（D1.3）+ D1.4 指代 0 残留 |

### 影响
- **历史 12 题 A/B 里的 t60 不再计入产品能力**：那一轮它的失败是题面缺陷，已在本卡修掉；
  后续重跑（t01,t04,t26,t49,t65 五题）**不含 t60**。
- 其余 65 题的 `expected` 与判定口径完全没变，历史数字仍可对照。

## D2 app 冒烟（2026-12-28，已执行）

环境（实测）：`profile=e2e`、端口 `8097`、MySQL `tool_d_30612`（Flyway V1–V17）、Redis `db6`、
向量集合 `kb_chunks_d2rev`、`APP_TOOL_AGENT_ENABLED=true` + allowlist=1 + intent-llm=on、
模型 `deepseek-flash`；`-Xmx1200m` 单实例，跑完已停。

命令：

```bat
python tools\eval\run_tool_e2e.py --base-url http://127.0.0.1:8097 ^
  --db tool_d_30612 --seed --ids t01,t16,t26,t34,t44 --profile full ^
  --out D:\ai-project\_leader\dispatch\d2rev\target\d2-smoke.jsonl
```

首跑（`SEED_OK` + `LOGIN_OK` 均通过，6 张表全落库）：

| id | category | rule | tableIds | 结果 | 判定 |
|---|---|---|---|---|---|
| t01 | count | TABLE_COUNT | [5001] | 共 4 条记录，即 4 人 | PASS |
| t16 | aggregate | TABLE_AGG | [5001] | 平均金额 100.25 | FAIL（期望 130.25） |
| t26 | rank | TABLE_RANK | [5001] | 最高 120.5，张三 | FAIL（期望 赵六/200） |
| t34 | lookup | EXACT_LOOKUP | [] | 学号 003 是李四 | FAIL（期望 张三） |
| t44 | enum | TABLE_ENUM | [5002] | 甲乙丙 + **丁公司** | PASS（判定宽松） |

汇总：`correct=2/5`、`tableCorrect=2/5`、`falseTriggers=[]`、`selectErrors=[]`、
`costMissing=0`、`p50=2.126s`、`p95=3.186s`、`costPerQuestion≈$0.00100`、`costTotal≈$0.00501`。

三次独立复跑（每题清会话，共 15 次）：`t16 3/3`、`t01 1/3`、`t26 0/3`、`t34 0/3`、`t44 0/3`，
合计 **4/15**。全部 D2 消耗累计 `$0.02365` / 152,596 tokens（`qa_usage` 25 行）。

**结论**：登录/SSE/落库/汇总/meta.toolAgent/usage/成本链路全部打通；
答案正确率不达标的原因有三，均**不是 S1/S1.1 回归**：

1. **数据集口径缺陷 + Stage1 过滤不确定**（D1.1 修）：`roster` caption 写「一年级三班」但含四班行。
   `t16` 首跑 100.25（三班 2 行均值）→ 复跑 3/3 都是 130.25（全表 4 行均值），即 Stage1
   是否给 `aggregate_table` 加 `班级=三班` 过滤**不确定**；`t26` 4 次均为三班口径（张三/120.5），
   期望却是全表 赵六/200。caption 与期望自相矛盾，产品行为也不自洽。
2. **枚举判定宽松**（D1.1 一并修）：多出的「丁公司」库里不存在（模型幻觉），
   按「包含期望全部值」被判 PASS，应加「不得含期望外值」。
3. **Stage1 规划不稳**（D3 前必须处理）：`t34`/`t44` 三次全部只调 `search_tables`，
   **从未调 `lookup_row`/`distinct_values`** → 无动作结果 → 拒答。
   首跑之所以「看起来对」，是前一题把表结构塞进了会话（串味），不是真实能力。

完整实测与证据见 `_leader/dispatch/d2rev/smoke.md`。

## 7. 复现与一致性

```powershell
# 重新生成 v2（期望值全部来自 fixture）
python tools\eval\build_tool_set_v2.py

# 只校验：现有 v2.json 是否与 fixture 推导一致（CI 可挂）
python tools\eval\build_tool_set_v2.py --check
```
`--check` 打印 `CHECK_OK` 即证明「数据集的期望值没有被手改偏离 fixture」。


## S2 A/B 12 题（2026-12-29，full vs compact，实测）

完整报告：`_leader/dispatch/s2rev/ab-12.md`。此处只记结论与口径，避免二次维护。

- **结论 FAIL（不等价）**：full 7/12、compact 5/12、两臂一致仅 **8/12**；4 题分歧是
  t26(rank)/t44(enum)/t49(column)/t65(column)，其中 3 题 compact 更差。
- 成本（分母 12 题，谷时 OFFPEAK）：full ¥0.0069/问、compact **¥0.0023/问**（−59%）；
  峰时 ×2 → ¥0.0137 / ¥0.0047，**两臂都超 ¥0.003 目标**。
- 延迟：p50 1.658 → 1.319（−21%）；**p95 2.179 → 2.462（compact 更差）**。
- 选表错误 0/12、误触发 0（两臂）。
- 根因（已定位到行）：compact 单轮的 `isActionTool()` 把 `get_table_schema` 判为「非动作」
  （仅认 `TABLE_COLUMN`，而 gate 给的是 `TABLE_NAME`）→ `used.isEmpty()` → 回退 RAG → 拒答。
  见 `s2rev/logs/23-ab-compact-boot2.log:127-131 / 150-153`。
- 口径提醒：
  1. 本轮的 `search_tables` **走 DB 精确回退**（`APP_TABLE_CARDS_ENABLED` 默认 false），
     **未验证**向量候选块截断→补轮这条路径。
  2. `done.usage` 的**计数**只含 Stage2（`usageSummary(snap, cost)` 里 `snap` 是 Stage2 快照），
     而 `costUsd` 取自合并记录（`recordMergedWithId` 的 Stage1+Stage2，`ChatService:328-331/464-483`）。
     即**成本正确、token 偏低**；token 字段不可用于复算成本。
- runner 已支持 `--profile {default,full,compact}` 与 `--rejudge`（离线重判历史 JSONL，不花钱）。

### D2 冒烟时暴露的题面缺陷（待 D1.4）
`t60`「这张表一共几行」依赖会话上文；runner 逐题清会话后无指代对象，`expected=0`（空白表 5006）
与模型行为无关，两臂都错属**题面缺陷**。建议改成「空白统计表一共几行」。

## D1.5 评测口径修正（2026-12-31）

**只改评测资产**（`build_tool_set_v2.py` / `tool_judge.py` / `tool-set-v2.json` / 本文），
产品代码零改动，不 commit。依据：D3 全量 100 题里 t36/t37/t47/t48 的 FAIL 属于「期望写错」而非产品错。

### 改了什么

| 题 | 旧期望 | 新期望 | 依据 |
| --- | --- | --- | --- |
| t36 | `fields={姓名:王五, 金额:120.5}` | `fields={金额:120.5}`；姓名进 `contextFields` + `contextExcludeValues` | 题面只问「学号 005 的金额」；产品 `ANSWER_RULES` 明确「只回用户问到的值，不扩散未请求列」 |
| t37 | `fields={姓名:赵六, 日期:2024-04-02}` | `fields={日期:2024-04-02}`；姓名仅旁证 | 同上（题面只问日期） |
| t47 | `mayTruncateAt: 50`（隐含只认截断） | + `preferredTool: distinct_values`；**全量 60 与「前 50+声明截断」二选一均可** | 「列出**所有**姓名」→ `distinct_values` 的 `maxDistinct=200` 能一次拿全 60；`get_table_rows` 默认 20/上限 50 物理上拿不全 |
| t48 | 同 t47 | 同 t47 | 同上 |

随手改的 runner（`tools/eval/run_tool_e2e.py`，**仅增记录字段**）：每题行多一个
`preferredTool`（来自 v2 的 `expected.preferredTool`），供 D3/`--rejudge` 输出里看「该用哪个工具」。
判定逻辑仍全在 `tool_judge.py`，runner 不参与判定。

判定实现（`tools/eval/tool_judge.py`）：

- `record`：`fields` 全命中是**唯一**通过条件；`contextFields` 只做负向校验
  （答案出现该列**其他值** → 「张冠李戴」FAIL），**不因缺姓名判 FAIL**。
- `enum`：有 `mayTruncateAt` 时先判**全量命中** → `全量 N 项命中（未截断）` PASS；
  否则回退「前 at 条命中 + 截断声明」；两条路都保留「不许出现期望外值」。
- 空答案/只给前 20 条（rows 默认 limit）→ 仍 FAIL（不放宽成「少答也算对」）。

### 验证（离线，不连实例、不花模型钱）

| 项 | 命令 | 结果 |
| --- | --- | --- |
| 重生成 | `python tools\eval\build_tool_set_v2.py` | `table_questions=66 normal=34`（分布不变） |
| 一致性 | `python tools\eval\build_tool_set_v2.py --check` | `CHECK_OK` |
| 判定单测 | `python tools\eval\selftest_tool_judge.py` | **ALL PASS pass=74 fail=0**（原 66，新增 8 条 D1.5） |
| 理想答案 | `python _leader\dispatch\d15\ideal_neg.py` | ideal **66/66 PASS**；负控 **63 PASS / 0 FAIL / 3 SKIP**（单值题无法构造集合负控）；普通题 34/34 `expectedRoute=rag` |
| 零成本重判 | `python tools\eval\run_tool_e2e.py --rejudge ...\d3-full.jsonl` | 见下 |

新增单测覆盖（`selftest_tool_judge.py`「D1.5 评测口径」段）：

- record 只问金额、不答姓名 → PASS；多答**正确**姓名 → PASS（不罚冗余）；
- record 答**错误**姓名（旁证列其他值）→ FAIL（张冠李戴）；
- record 缺题面请求字段 → FAIL；
- enum 全量 60 → PASS；只给前 20 → FAIL；前 50+声明截断 → PASS；空答案 → FAIL。

### 零成本重判 D3 全量（口径生效证据）

用 D3 的原始 JSONL（`_leader/dispatch/d3/ws/target/d3-full.jsonl`，100 题 = 66 表 + 34 普通）
按**新** v2 期望重判，不重跑模型：

| 指标 | D3 严格口径（d3-full-rejudge2） | D1.5 口径 | 变化 |
| --- | --- | --- | --- |
| 总正确 | 82/100 | **84/100** | +2 |
| 表题正确 | 48/66 | **50/66** | +2（t36/t37 转 PASS） |
| 普通题 | 34/34 | 34/34 | 不变 |
| 逐题翻转 | — | 只有 `t36 False→True`、`t37 False→True` | 无反向翻转 |

- t36 实答「学号 005 的金额为 120.5 [1]。」、t37 实答「学号 006 的日期是 2024-04-02 [1]。」——
  产品按「只回问到的值」输出，旧期望因缺姓名判错，**是口径 bug**，已修。
- **t47/t48 仍 FAIL，且是真缺陷**（不是口径问题）：两题实答都是
  `知识库中未找到相关内容`，`tableIds=[]`（表发现根本没命中 60 行表 5004），
  `toolNames` 分别是 `get_table_rows` / `distinct_values`（工具名对、但没拿到表）。
  口径已放到最宽（全量或截断皆可）仍拿不到任何姓名 → 保留 FAIL，归 **S3 观察项**。
- t52（gate 超时回 RAG）属产品编排问题，**不在本卡**，同归 S3。

### 口径边界（不藏）

- 本次**没有**放宽「答对才算对」：t47/t48 只是「全量或截断都接受」，不含「部分答对」。
- `preferredTool` 只是记录字段，runner 输出到行里供诊断，**不参与判定**。
- 3 条 SKIP 负控是单值集合题（t42/t43 班级只有 1 个值、t55 列只有 1 列），
  构造不出「少一项」的负控，属预期行为。
