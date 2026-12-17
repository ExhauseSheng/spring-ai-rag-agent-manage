# 检索评测集 v1（golden-set-v1）

> **数据来源：主库 `spring_ai_rag_agent_manage`（只读采样，未写入任何数据）。**
> 覆盖 3 个知识库：雅思专享知识库（`2133425897031151618`，7 篇剑9阅读原文解析，共 364 段）、
> M2测试库A（`2130599512159920130`）、测试库A（`2129044697994842114`）。
> 生成时间 2026-12-17。机器可读版本见同目录 `golden-set-v1.json`。

## ⚠ 更正说明（v1.1 · 2026-12-17 修正）

本文件 v1 初版有两处**证据错误**，现更正，原结论作废：

1. **验证 SQL 列名错误**：初版写的是 `document_id` / `chunk_index`，但 `document_chunk` 的真实列是 **`doc_id`** / **`seq`**（见 `V2__init_m2.sql:28,29`）。初版那段 SQL 在真库上会 `Unknown column` 直接失败，**因此初版「30/30 自动校验通过」的结论不可采信**。
2. **`multi_doc` + `match_mode=all` 的 `answer_span` 设计不成立**：M01/M02 各含两个事实、分别落在两个 chunk，初版用「／」把两条拼成一个 span，任何单段都不可能逐字命中（实测 4 条断言 miss）。

**修正后的真实结果**：用正确列名重写校验器 `tools/eval/verify-golden.js` 复跑 → `span_verified=27/27`（M01/M02 各拆 2 条，总断言数 27），`kb_mismatch=NONE`，`chunk_not_in_db=NONE`。可复跑命令见下节。

> **定位声明**：本套 v1 仅用于 **方向性对照与回归防退化**（rerank 有没有用、往哪个方向调），**不用于证明「Recall@5 提升 ≥10pp」的统计显著性**；要让 10pp 显著，v2 需扩到 **≥60 题**。

## 构成统计

| difficulty | 题数 | 题号 |
| --- | --- | --- |
| direct | 8 | D01, D02, D03, D04, D05, D06, D07, D08 |
| paraphrase | 9 | P01, P02, P03, P04, P05, P06, P07, P08, P09 |
| table | 4 | T01, T02, T03, T04 |
| multi_doc | 4 | M01, M02, MKB-01, MKB-02 |
| no_answer | 5 | NA-01, NA-02, NA-03, NA-04, NA-05 |
| **合计** | **30** | |

达标核对：总数 30（要求 20–30）；`no_answer` 5（≥3）；`table` 4（≥2）；`paraphrase` 9（≥5）；`multi_doc` 4（≥2）；跨 3 个知识库。

## 评测口径（重要）

- `match_mode=any`（默认）：`expected_chunk_ids` 中**任一分段**进入 top-k 即命中；单答案题都属此类。
- `match_mode=all`：`expected_chunk_ids` **全部分段**都要进入 top-k 才算命中，只用于跨文档题。
- `no_answer` 题不参与 Recall，单独统计**拒答率**。
- **注**：`match_mode` 是本套在任务书字段之外新增的可选字段，runner 不使用时可一律按 `any` 处理。
- **`expected_spans`（v1.1 新增）**：仅 `match_mode=all` 的 multi_doc 题使用，形如
  `[{"chunk_id": "...", "span": "..."}]`，**每条 span 独立校验必须逐字出现在对应 chunk 正文中**。
  这类题的 `answer_span` 置 `null`（因为是两个及以上独立事实，不存在一个单段 span 能同时覆盖）。
  `expected_chunk_ids` 仍等于各 span 的 chunk 去重列表，`match_mode=all` 语义不变（全部 chunk 都要进 top-k）。
- **关于「跨知识库」**：系统召回接口是单库维度（`VectorStore` 侧 `filterExpression: kb_id == <kbId>`），**没有跨库联合召回**。
  因此「至少 2 题跨 2 个知识库」落地为：数据集覆盖 3 个知识库 + **MKB-01 / MKB-02 同一问句、不同 `kb_id`**，用来验证多库覆盖与 kb 隔离（两题必须各自只命中自己库的分段）。

## 判定口径三层（重要：解决「答案同时出现在相邻分段」的问题）

这批语料是「原文 + 译文 + 答案解析」的 Markdown 长文，切分后有**重叠**（相邻段落共享句子），另有解析段落引用了原文原句。
实测：30 题里有 **8 题**的答案片段在同文档的多个分段中都出现（json 里已给每题 `alt_chunk_ids`；M01/M02 按 `expected_spans` 计）。

因此**不要只做「chunk_id 完全相等」的严格判定**，否则排序正确也会被判错。建议按下面三层选一层，并在报告里写明用了哪层：

| 口径 | 命中定义 | 适用 |
| --- | --- | --- |
| **primary（推荐）** | 召回结果（top-k 段的正文）中**出现 span**；多事实题（M01/M02）要求 **`expected_spans` 全部命中** | rerank 前后对比、Recall@k 绝对值 |
| secondary | 召回 chunk_id ∈ expected_chunk_ids ∪ alt_chunk_ids（M01/M02 需全部命中） | 只能用 chunk_id 判定的 runner |
| strict | 召回 chunk_id ∈ expected_chunk_ids（M01/M02 需全部命中） | 只做同口径回归，不用于比较绝对值 |

`no_answer` 题：hits 为空或 `refusal=true`（触发「知识库中未找到相关内容。」）即算通过。

> 诚实说明：strict 口径下有多题存在"命中相邻重叠段也被判未命中"的假阴性风险，这是**语料特性**不是题目错误；
> 但如果你想要一套在 strict 口径下也干净的题，需要挑「答案只出现在唯一分段」的语料——本项目现有库里只有 M2 库的短文档满足，题目数量不足以凑满 20 题。所以这里选择 primary 口径，并把风险量化写出来。

## 验证 SQL 与结果（v1.1 修正版，可复跑）

校验器：`tools/eval/verify-golden.js`（只读，独立于 runner）。它做三件事：

1. 每条 span 逐字出现在其指定 chunk 的正文中；
2. 该 chunk 所属 `document.kb_id` 等于题目的 `kb_id`；
3. 引用的 chunk 真实存在于 `document_chunk`。

复跑命令（仓库根目录）：

```bash
node tools/eval/verify-golden.js
# 可选：--db <库名> --file <json路径>；连接信息可用 DB_HOST/DB_PORT/DB_USER/DB_PASSWORD 覆盖（默认 root/root@localhost:3306）
```

**必须注意**：mysql2 连接必须开 `supportBigNumbers: true` + `bigNumberStrings: true`。雪花 id 是 19 位、超过 JS `Number.MAX_SAFE_INTEGER`，不开这个选项会被转成 number 丢精度，表现为「行查到了但逐题全 miss」（本轮踩过）。

实测对照（同一张表同一列）：

```
不开: 2130617701166039000 (number)  | 2130617703305134000 (number)
开启: 2130617701166039041 (string)  | 2130617703305134081 (string)
```

等价的手工 SQL（列名已按真实表结构修正）：

```sql
-- document_chunk 真实列：id, doc_id, seq, content, char_count, source_ref, ...
SELECT c.id, c.seq, LEFT(REPLACE(REPLACE(c.content,'\r',''),'\n',' '), 120) AS head
FROM document_chunk c
WHERE c.id IN (<该题 expected_chunk_ids 或 expected_spans[].chunk_id>);

-- 所属库必须等于题目 kb_id
SELECT c.id, d.kb_id
FROM document_chunk c JOIN document d ON d.id = c.doc_id
WHERE c.id IN (<同上>);
```

**实跑输出（`node tools/eval/verify-golden.js`，完整贴出）**：

```
--- per-question ---
D01 [direct] spans=1 ok
D02 [direct] spans=1 ok
D03 [direct] spans=1 ok
D04 [direct] spans=1 ok
D05 [direct] spans=1 ok
D06 [direct] spans=1 ok
D07 [direct] spans=1 ok
D08 [direct] spans=1 ok
P01 [paraphrase] spans=1 ok
P02 [paraphrase] spans=1 ok
P03 [paraphrase] spans=1 ok
P04 [paraphrase] spans=1 ok
P05 [paraphrase] spans=1 ok
P06 [paraphrase] spans=1 ok
P07 [paraphrase] spans=1 ok
P08 [paraphrase] spans=1 ok
P09 [paraphrase] spans=1 ok
T01 [table] spans=1 ok
T02 [table] spans=1 ok
T03 [table] spans=1 ok
T04 [table] spans=1 ok
M01 [multi_doc] spans=2 ok
M02 [multi_doc] spans=2 ok
MKB-01 [multi_doc] spans=1 ok
MKB-02 [multi_doc] spans=1 ok
NA-01 [no_answer] spans=0 (no_answer)
NA-02 [no_answer] spans=0 (no_answer)
NA-03 [no_answer] spans=0 (no_answer)
NA-04 [no_answer] spans=0 (no_answer)
NA-05 [no_answer] spans=0 (no_answer)
db=spring_ai_rag_agent_manage file=docs\eval\golden-set-v1.json
questions=30
span_assertions=27 distinct_chunks=25 db_rows_found=25
span_verified=27/27
kb_mismatch=NONE
chunk_not_in_db=NONE
no_answer=5 ids=NA-01,NA-02,NA-03,NA-04,NA-05
difficulty={"direct":8,"paraphrase":9,"table":4,"multi_doc":4,"no_answer":5}
```

反向对照（证明校验器不是橡皮章）：把 D01 的 `answer_span` 改成一句库里不存在的话，副本存到临时目录（不写入项目）后跑
`node tools/eval/verify-golden.js --file <临时副本>` → `span_verified=26/27`，并明确列出
`SPAN_MISS D01: chunk=2133426857975558146 ... first20At=-1`，退出码 1。说明 span 级校验真会变红。

抽样输出（同一连接配置，`JOIN document d ON d.id = c.doc_id` 取 `filename`）：

```
2130617701166039041 seq=1 kb=2130599512159920130 file=sample.md | # 第一章 入门 ... ## 1.1 安装步骤 第一步：安装 Java 21。第二步：配置 Maven 仓库。
2133426857975558146 seq=2 kb=2133425897031151618 file=剑9T1P1_原文解析.md | ) - [三、复盘要点] ... **【第1段】**  William Henry Perkin was born on March 12, 1838, in London, England.
2133426858260770820 seq=21 kb=2133425897031151618 file=剑9T1P2_原文解析.md | 味着我们最近的邻居也许在 100 光年之外 ... **【D】**  ...radio waves in the frequency range 1000 to 3000 MHz...
2133426887927083011 seq=3 kb=2133425897031151618 file=剑9T2P1_原文解析.md | -i-段) ... ## 一、答案速查表（Q1-13） | 题号 | 题型 | 答案 | | 1 | 段落信息配对 | H | ...
2133426897225854978 seq=5 kb=2133425897031151618 file=剑9T2P3_原文解析.md | 8-段) ... ## 一、答案速查表（Q27-40） | 题号 | 题型 | 答案 | | 27 | 单选 | C | ...
```

## 逐题说明（为什么这题该命中这段）

### D01 [direct]

- 问题：珀金（William Henry Perkin）是哪一年、在哪里出生的？
- 知识库：`2133425897031151618`（雅思专享知识库）
- 命中分段 `2133426857975558146`（doc=`2133426856364945409` seq=2，文件名 `剑9T1P1_原文解析.md`）
  - 答案片段：`born on March 12, 1838, in London, England`
  - 该段前 80 字：`) - [三、复盘要点](#三复盘要点)  ---  ## 一、原文与译文  **【第1段】**  William Henry Perkin was born `
- 为什么该命中：第1段首句即为出生信息，问法几乎照抄原文，向量相似度应最高。
- 备注：基础事实题；确认 top-5 能覆盖最直白的查询。

### D02 [direct]

- 问题：珀金几岁进入皇家化学学院？
- 知识库：`2133425897031151618`（雅思专享知识库）
- 命中分段 `2133426857975558149`（doc=`2133426856364945409` seq=5，文件名 `剑9T1P1_原文解析.md`）
  - 答案片段：`entering in 1853, at the age of 15`
  - 该段前 80 字：`Royal College of Chemistry, which he succeeded in entering in 1853, at the age o`
- 为什么该命中：原文直接给出 1853 年、15 岁入学；问句只问年龄。
- 备注：数字直查；易与第2段其他年份混淆。
- 同文重叠分段（同样含该答案片段，判定可计入）：`2133426857975558150, 2133426857975558151`

### D03 [direct]

- 问题：世界上第一批合成染色织物是哪一年生产出来的？
- 知识库：`2133425897031151618`（雅思专享知识库）
- 命中分段 `2133426858042667018`（doc=`2133426856364945409` seq=26，文件名 `剑9T1P1_原文解析.md`）
  - 答案片段：`world's first synthetically dyed material in 1857`
  - 该段前 80 字：`可图。于是，尽管导师霍夫曼强烈反对，他还是离开了学院，去缔造现代化学工业。  **【第9段】**  With the help of his father an`
- 为什么该命中：第9段明确 the world's first synthetically dyed material in 1857。
- 备注：年份直查。

### D04 [direct]

- 问题：是谁最早发现并鼓励珀金的化学天赋？
- 知识库：`2133425897031151618`（雅思专享知识库）
- 命中分段 `2133426857975558148`（doc=`2133426856364945409` seq=4，文件名 `剑9T1P1_原文解析.md`）
  - 答案片段：`perceived by his teacher, Thomas Hall`
  - 该段前 80 字：`的热情坚定下来的，是他在已故祖父家中偶然闯入的一间破旧却仍能使用的实验室。  **【第2段】**  As a student at the City of Lo`
- 为什么该命中：第2段写明天赋被老师 Thomas Hall 看在眼里并加以鼓励。
- 备注：Faraday 是判断题里的干扰项，正答是 Thomas Hall。
- 同文重叠分段（同样含该答案片段，判定可计入）：`2133426858109775874`

### D05 [direct]

- 问题：SETI 科学家在讨论'人类是否孤独'时，对 UFO 的态度是什么？
- 知识库：`2133425897031151618`（雅思专享知识库）
- 命中分段 `2133426858214633475`（doc=`2133426856436248577` seq=12，文件名 `剑9T1P2_原文解析.md`）
  - 答案片段：`UFOs (Unidentified Flying Objects) are generally ignored`
  - 该段前 80 字：`们应对生存威胁（核战争、全球污染以及我们尚未发现的其他威胁）的经验传授给我们。  **【B】**  In discussing whether we are a`
- 为什么该命中：B 段两条基本规则的第一条就是 UFO 通常被忽略。
- 备注：缩写直查（UFO/SETI）。

### D06 [direct]

- 问题：SETI 定向搜索使用的世界最大射电望远镜分别位于哪里？
- 知识库：`2133425897031151618`（雅思专享知识库）
- 命中分段 `2133426858260770822`（doc=`2133426856436248577` seq=23，文件名 `剑9T1P2_原文解析.md`）
  - 答案片段：`Arecibo, Puerto Rico and the French telescope in Nancy`
  - 该段前 80 字：`lion per year for ten years to conduct a thorough search for extra-terrestrial l`
- 为什么该命中：D 段明确 Arecibo, Puerto Rico 与 French telescope in Nancy。
- 备注：地名直查，答案分布在一句之内。

### D07 [direct]

- 问题：海龟与鲸、儒艮相比，在'回归海洋'这件事上有什么不同？
- 知识库：`2133425897031151618`（雅思专享知识库）
- 命中分段 `2133426887335686146`（doc=`2133426856436248578` seq=8，文件名 `剑9T1P3_原文解析.md`）
  - 答案片段：`turtles still lay their eggs on beaches`
  - 该段前 80 字：`ng time ago and, like all vertebrate returnees to the water, they breathe air. H`
- 为什么该命中：第2段末句：turtles still lay their eggs on beaches，即不如鲸/儒艮彻底。
- 备注：与 P07 同主题但段落不同（第2段 vs 第5段）。
- 同文重叠分段（同样含该答案片段，判定可计入）：`2133426887335686147, 2133426887335686148`

### D08 [direct]

- 问题：新西兰对学龄儿童听力损失的研究持续了多久？结论比例是多少？
- 知识库：`2133425897031151618`（雅思专享知识库）
- 命中分段 `2133426888010969098`（doc=`2133426856507551745` seq=24，文件名 `剑9T2P1_原文解析.md`）
  - 答案片段：`research carried out over two decades that 6-10% of children`
  - 该段前 80 字：`看全文走向，新西兰只是案例。  ---  ## 三、原文英中对照（A-I 段）  ### A 段  Hearing impairment or other au`
- 为什么该命中：A 段原文把 two decades 与 6-10% 放在同一句。
- 备注：两个数字同句，检验召回是否覆盖整段而非半句。

### P01 [paraphrase]

- 问题：1856 年时奎宁（抗疟药）的市场供应出现了什么情况？
- 知识库：`2133425897031151618`（雅思专享知识库）
- 命中分段 `2133426857975558154`（doc=`2133426856364945409` seq=10，文件名 `剑9T1P1_原文解析.md`）
  - 答案片段：`demand for the drug was surpassing the available supply`
  - 该段前 80 字：`年轻的助手。不久之后，珀金取得了那项既为他带来名望、也带来财富的科学突破。  **【第4段】**  At the time, quinine was the o`
- 为什么该命中：问句用'市场供应情况'改写 demand exceeding supply；原文用 surpassing the available supply。
- 备注：同义改写：供需 => demand/supply；同段还有 malaria/cinchona。

### P02 [paraphrase]

- 问题：珀金在决定投产染料前，向谁征询了商业建议？
- 知识库：`2133425897031151618`（雅思专享知识库）
- 命中分段 `2133426858042667014`（doc=`2133426856364945409` seq=22，文件名 `剑9T1P1_原文解析.md`）
  - 答案片段：`asked advice of Scottish dye works owner Robert Pullar`
  - 该段前 80 字：`这个发现的反应中那近乎本能的一点：他几乎立刻就看出这种新染料具有商业潜力。  **【第8段】**  Perkin originally named his dy`
- 为什么该命中：问句用'征询商业建议'改写 asked advice；答案是苏格兰染厂老板 Robert Pullar。
- 备注：同义改写：征询建议 => asked advice。

### P03 [paraphrase]

- 问题：珀金发明的合成染料如今在医学上还被用于什么方向？
- 知识库：`2133425897031151618`（雅思专享知识库）
- 命中分段 `2133426858042667023`（doc=`2133426856364945409` seq=31，文件名 `剑9T1P1_原文解析.md`）
  - 答案片段：`their current use is in the search for a vaccine against malaria`
  - 该段前 80 字：`al research in many ways. For instance, they were used to stain previously invis`
- 为什么该命中：问句用'如今/医学方向'改写 their current use；原文给出 search for a vaccine against malaria。
- 备注：同义改写：如今 => current；医学 => 疫苗。
- 同文重叠分段（同样含该答案片段，判定可计入）：`2133426858122358790`

### P04 [paraphrase]

- 问题：SETI 科学家假设外星生命应当具备怎样的化学基础？
- 知识库：`2133425897031151618`（雅思专享知识库）
- 命中分段 `2133426858214633477`（doc=`2133426856436248577` seq=14，文件名 `剑9T1P2_原文解析.md`）
  - 答案片段：`a chemistry, like us, based on carbon and water`
  - 该段前 80 字：`ive on a planet orbiting a star like our Sun, and perhaps most restrictively, ha`
- 为什么该命中：问句用'化学基础'指代 have a chemistry ... based on carbon and water。
- 备注：同义改写：化学基础 => chemistry based on carbon and water。
- 同文重叠分段（同样含该答案片段，判定可计入）：`2133426858214633478, 2133426858214633479`

### P05 [paraphrase]

- 问题：按文中估计，平均多少颗恒星中可能有一颗带生命的行星？
- 知识库：`2133425897031151618`（雅思专享知识库）
- 命中分段 `2133426858214633481`（doc=`2133426856436248577` seq=18，文件名 `剑9T1P2_原文解析.md`）
  - 答案片段：`one in 100,000 stars might have a life-bearing planet`
  - 该段前 80 字：`erse, it seems inconceivable that at least one of these planets does not have a `
- 为什么该命中：问句用'平均多少颗...有一颗'改写 one in 100,000 stars might have ...。
- 备注：同义改写 + 数字；同段还有 100 billion stars、100 light years 干扰。

### P06 [paraphrase]

- 问题：耶鲁大学的两位研究者测量了多少种现存龟类的骨骼？
- 知识库：`2133425897031151618`（雅思专享知识库）
- 命中分段 `2133426887419572227`（doc=`2133426856436248578` seq=15，文件名 `剑9T1P3_原文解析.md`）
  - 答案片段：`71 species of living turtles and tortoises`
  - 该段前 80 字：`也像海豚——在水里。海龟就没那么明显了。一种判断方法是测量它们前肢的骨骼。  **【第4段】**  Walter Joyce and Jacques Gauth`
- 为什么该命中：问句用'现存龟类'改写 living turtles and tortoises，答案是 71 种。
- 备注：同义改写 + 数字；人名也在同段。

### P07 [paraphrase]

- 问题：现代陆龟的祖先在演化史上经历了什么？
- 知识库：`2133425897031151618`（雅思专享知识库）
- 命中分段 `2133426887503458306`（doc=`2133426856436248578` seq=21，文件名 `剑9T1P3_原文解析.md`）
  - 答案片段：`their ancestors were among those who went back to the water`
  - 该段前 80 字：`consisting of aquatic turtles. This suggests that modern land tortoises have not`
- 为什么该命中：问句问'祖先经历了什么'，原文答 went back to the water 再 re-emerged onto the land。
- 备注：同义改写；论点'双重回归'与 D07 的'产卵'不同。

### P08 [paraphrase]

- 问题：反传统思考者（iconoclast）的大脑有什么不同之处？
- 知识库：`2133425897031151618`（雅思专享知识库）
- 命中分段 `2133426897225854988`（doc=`2133426856578854914` seq=15，文件名 `剑9T2P3_原文解析.md`）
  - 答案片段：`work around the perceptual shortcuts that plague most people`
  - 该段前 80 字：`"we are **hardly ever aware of** them"（几乎意识不到）。  **31. According to the writer, `
- 为什么该命中：问句用'大脑不同之处'改写 work around the perceptual shortcuts。
- 备注：同义改写：认知陷阱 => perceptual shortcuts。
- 同文重叠分段（同样含该答案片段，判定可计入）：`2133426897376849932`

### P09 [paraphrase]

- 问题：描述派与规定派的对立被类比成什么政治框架？
- 知识库：`2133425897031151618`（雅思专享知识库）
- 命中分段 `2133426902925914119`（doc=`2133426856650158081` seq=54，文件名 `剑9T3P1_原文解析.md`）
  - 答案片段：`quasi-political terms - of radical liberalism vs elitist conservatism`
  - 该段前 80 字：`dition. The opposition has even been presented in quasi-political terms - of rad`
- 为什么该命中：问句用'政治框架'直接对应 quasi-political terms。
- 备注：同义改写：政治框架 => quasi-political terms。

### T01 [table]

- 问题：《Children with auditory problems》第 4 题（段落信息配对）的答案字母是什么？
- 知识库：`2133425897031151618`（雅思专享知识库）
- 命中分段 `2133426887927083011`（doc=`2133426856507551745` seq=3，文件名 `剑9T2P1_原文解析.md`）
  - 答案片段：`| 4 | 段落信息配对 | I |`
  - 该段前 80 字：`-i-段) - [四、复盘要点](#四复盘要点)  ---  ## 一、答案速查表（Q1-13）  | 题号 | 题型 | 答案 | | --- | --- |`
- 为什么该命中：该段是 Markdown 答案速查表，第 4 行明写段落信息配对对应 I。
- 备注：表格题：正文段落没有'第4题答案'式表述，只能靠表格召回。

### T02 [table]

- 问题：《Venus in transit》第 18 题人物信息配对的答案是谁？
- 知识库：`2133425897031151618`（雅思专享知识库）
- 命中分段 `2133426893253849094`（doc=`2133426856574660609` seq=5，文件名 `剑9T2P2_原文解析.md`）
  - 答案片段：`| 18 | 人物信息配对 | D（Johann Franz Encke） |`
  - 该段前 80 字：`g-段) - [四、复盘要点](#四复盘要点)  ---  ## 一、答案速查表（Q14-26）  | 题号 | 题型 | 答案 | | --- | --- |`
- 为什么该命中：答案速查表第 18 行给出 D（Johann Franz Encke）。
- 备注：表格题。

### T03 [table]

- 问题：《A neuroscientist reveals how to think differently》第 34 题的判断答案是什么？
- 知识库：`2133425897031151618`（雅思专享知识库）
- 命中分段 `2133426897225854978`（doc=`2133426856578854914` seq=5，文件名 `剑9T2P3_原文解析.md`）
  - 答案片段：`| 34 | 判断 | NOT GIVEN |`
  - 该段前 80 字：`8-段) - [四、复盘要点](#四复盘要点)  ---  ## 一、答案速查表（Q27-40）  | 题号 | 题型 | 答案 | | --- | --- |`
- 为什么该命中：答案速查表第 34 行答案列为 NOT GIVEN。
- 备注：表格题；与 T2P2 的 25 题同为 NOT GIVEN，可检验区分度。

### T04 [table]

- 问题：《Attitudes to language》第 9 题选词填空的答案字母是什么？
- 知识库：`2133425897031151618`（雅思专享知识库）
- 命中分段 `2133426902745559042`（doc=`2133426856650158081` seq=6，文件名 `剑9T3P1_原文解析.md`）
  - 答案片段：`| 9 | 选词填空 | H |`
  - 该段前 80 字：`照6-段) - [四、复盘要点](#四复盘要点)  ---  ## 一、答案速查表（Q1-13）  | 题号 | 题型 | 答案 | | --- | --- |`
- 为什么该命中：答案速查表第 9 行选词填空对应 H。
- 备注：表格题。

### M01 [multi_doc]（match_mode=all）

- 问题：剑9 Test 2 的 Passage 2 与 Passage 3，哪一篇答案速查表里的 NOT GIVEN 更多？各几题？
- 知识库：`2133425897031151618`（雅思专享知识库）
- 命中分段 `2133426893253849094`（doc=`2133426856574660609` seq=5，文件名 `剑9T2P2_原文解析.md`）
  - 答案片段（span #1，本段独立校验）：`| 25 | TRUE/FALSE/NOT GIVEN | NOT GIVEN |`
  - 该段前 80 字：`g-段) - [四、复盘要点](#四复盘要点)  ---  ## 一、答案速查表（Q14-26）  | 题号 | 题型 | 答案 | | --- | --- |`
- 命中分段 `2133426897225854978`（doc=`2133426856578854914` seq=5，文件名 `剑9T2P3_原文解析.md`）
  - 答案片段（span #2，本段独立校验）：`| 34 | 判断 | NOT GIVEN |`
  - 该段前 80 字：`8-段) - [四、复盘要点](#四复盘要点)  ---  ## 一、答案速查表（Q27-40）  | 题号 | 题型 | 答案 | | --- | --- |`
- 为什么该命中：需同时看两张答案速查表：T2P2 只有 25 题（1 题），T2P3 有 34、36 两题（2 题），结论 T2P3 更多。
- 备注：跨文档计数；两个分段都命中才算通过（match_mode=all）。
- **v1.1 修正**：原 `answer_span` 用「／」把两条拼接，任何单段都不可能逐字命中（schema 缺陷）；现改为 `expected_spans` 两条独立断言，`answer_span=null`。
- 同文重叠分段（同样含该答案片段，判定可计入）：`2133426893253849095`

### M02 [multi_doc]（match_mode=all）

- 问题：SETI 扫描外星信号使用的射电频段是多少？金星凌日观测最终把日地距离定为多少公里？
- 知识库：`2133425897031151618`（雅思专享知识库）
- 命中分段 `2133426858260770820`（doc=`2133426856436248577` seq=21，文件名 `剑9T1P2_原文解析.md`）
  - 答案片段（span #1，本段独立校验）：`radio waves in the frequency range 1000 to 3000 MHz`
  - 该段前 80 字：`味着我们最近的邻居也许在 100 光年之外——用天文学的尺度说，几乎是隔壁了。  **【D】**  An alien civilisation could ch`
- 命中分段 `2133426893291597827`（doc=`2133426856574660609` seq=15，文件名 `剑9T2P2_原文解析.md`）
  - 答案片段（span #2，本段独立校验）：`153,340,000 km`
  - 该段前 80 字：`D Encke）对四句话，**一一对应、不重复**。先读人名再扫原文，人名所在段落就是答案段。  **18. He calculated the distanc`
- 为什么该命中：两个事实分属 T1P2（1000–3000 MHz）与 T2P2（Encke 定出 153,340,000 km），必须两篇都召回。
- 备注：跨文档事实；match_mode=all。
- **v1.1 修正**：原 `answer_span` 用「／」拼接两条事实，单段无法命中；现改为 `expected_spans` 两条独立断言，`answer_span=null`。
- 同文重叠分段（同样含该答案片段，判定可计入）：`2133426893497118722`

### MKB-01 [multi_doc]

- 问题：安装步骤的第一步是什么？
- 知识库：`2130599512159920130`（M2测试库A）
- 命中分段 `2130617701166039041`（doc=`2130617699370876929` seq=1，文件名 `sample.md`）
  - 答案片段：`第一步：安装 Java 21`
  - 该段前 80 字：`# 第一章 入门 这是第一章的引言段落，介绍系统背景与总体目标。本章帮助读者建立整体认识。  ## 1.1 安装步骤 第一步：安装 Java 21。第二步：配置`
- 为什么该命中：M2测试库A 的 sample.md 1.1 安装步骤：第一步安装 Java 21。
- 备注：多库覆盖：同一问句在另一个知识库。

### MKB-02 [multi_doc]

- 问题：安装步骤的第一步是什么？
- 知识库：`2129044697994842114`（测试库A）
- 命中分段 `2130628603223293953`（doc=`2130628603160379394` seq=1，文件名 `sample.md`）
  - 答案片段：`第一步：安装 Java 21`
  - 该段前 80 字：`# 第一章 入门 这是第一章的引言段落，介绍系统背景与总体目标。本章帮助读者建立整体认识。  ## 1.1 安装步骤 第一步：安装 Java 21。第二步：配置`
- 为什么该命中：测试库A 的 sample.md 同源内容，第一步同为安装 Java 21。
- 备注：多库覆盖：与 MKB-01 同问句不同 kb_id，验证 kb 过滤不串库。

### NA-01 [no_answer]

- 问题：珀金的妻子是谁？
- 知识库：`2133425897031151618`（雅思专享知识库）
- 期望命中：**无**（应拒答）
- 为什么该命中：库内 Perkin 传记只写出生、求学、染料商业与后续研究，从没提婚姻。
- 备注：反证：wife/married/spouse/daughter 全部 0 命中。

### NA-02 [no_answer]

- 问题：珀金是否获得过诺贝尔奖？
- 知识库：`2133425897031151618`（雅思专享知识库）
- 期望命中：**无**（应拒答）
- 为什么该命中：全库无任何奖项表述；1856 年也早于诺贝尔奖设立。
- 备注：反证：Nobel/award/medal/prize/honour 全部 0 命中。

### NA-03 [no_answer]

- 问题：深海鮟鱇鱼的天敌是什么？
- 知识库：`2130599512159920130`（M2测试库A）
- 期望命中：**无**（应拒答）
- 为什么该命中：deepsea.txt 只描述发光器诱捕猎物、栖息海沟底部与水压，未提天敌。
- 备注：反证：天敌/捕食/predator/enemy 在 M2测试库A 全部 0 命中。

### NA-04 [no_answer]

- 问题：剑9 里关于量子计算的讨论主要观点是什么？
- 知识库：`2133425897031151618`（雅思专享知识库）
- 期望命中：**无**（应拒答）
- 为什么该命中：七篇主题是化学史/天文/生物演化/语言态度，无量子计算。
- 备注：反证：quantum/量子 全库 0 命中。

### NA-05 [no_answer]

- 问题：气候变暖对海龟的性别比例有什么影响？
- 知识库：`2133425897031151618`（雅思专享知识库）
- 期望命中：**无**（应拒答）
- 为什么该命中：T1P3 讲海龟演化与双重回归，完全没有气候变化内容。
- 备注：反证：climate change/气候变化 全库 0 命中；tortoise 必被召回，是最难的高相似度干扰题。

## no_answer 反证（为什么这些题库里确实没有答案）

反证方法：对每题**核心实义词**在对应知识库内做全量 `LIKE` 计数，全部 0 命中才判 `no_answer`。

```sql
SELECT COUNT(*) FROM document_chunk c JOIN document d ON d.id=c.doc_id
WHERE d.kb_id = <kbId> AND c.content LIKE '%<关键词>%';
```

| 题号 | 检索关键词（全部 0 命中） | 说明 |
| --- | --- | --- |
| NA-01 | `wife` `married` `spouse` `daughter` | Perkin 传记无婚姻信息 |
| NA-02 | `Nobel` `award` `medal` `prize` `honour` | 全库无奖项表述 |
| NA-03 | `predator` `enemy` `天敌` `捕食`（M2测试库A） | deepsea.txt 只讲发光器与海沟环境 |
| NA-04 | `quantum` `量子` | 七篇主题为化学史/天文/演化/语言 |
| NA-05 | `climate change` `气候变化` | T1P3 讲海龟演化，无气候内容 |

> `son ` 在库内有 9 处命中，但逐条核对上下文全是 `reason`/`Nelson`/`person`/`iconoclast` 等词子串，与亲属无关，不影响 NA-01 结论。

## 使用建议

- POC-2（rerank）对比时，用 **25 道非 no_answer 题**算 Recall@5，**5 道 no_answer** 单独算拒答率。
- 建议同时记 Recall@1 与 MRR：`table`/`multi_doc` 题对 rerank 最敏感，只看 Recall@5 会掩盖排序改善。
- 刻意保留高相似度干扰（NA-05 的 tortoise、D04 的 Faraday、P01/P03 同为疟疾话题），避免指标虚高。

## 统计功效（必看：这套题能/不能支撑什么结论）

关键事实：非拒答题 **25 道**，所以：

| 指标 | 数值 |
| --- | --- |
| **1 道题的翻转 = ** | **4.0 个百分点** |
| 「Recall@5 提升 ≥10pp」等价于 | **只多命中 2.5 道题** |
| 配对检验（McNemar，单侧，全同向翻转）达到 p<0.05 的最小翻转数 | **6 道 = 24pp** |

**结论（不粉饰）：**

1. **能支撑**「明显变好 / 明显变差」这种方向性判断：多命中 2–3 道题就是 8–12pp，肉眼可辨。
2. **不能支撑**「提升 ≥10pp」作为一个**统计显著**的结论：10pp 只需 2.5 题翻转，但 2.5 题在 n=25 下**完全不显著**（McNemar 要 6 题同向才 p<0.05，即 24pp）。
   换句话说，25 题规模下，"10pp" 这个门槛**低于统计噪声**，测出来 10pp 也可能只是抖动。
3. **必须怎么做**：把 10pp 当**效应量描述**而不是显著性结论，并且：
   - 同一套题跑 **≥3 次**并报均值与极差（主要排除检索抖动）；
   - 同时报 **Recall@1 / MRR**（table/multi_doc 题对排序最敏感，Recall@5 容易饱和看不出差别）；
   - 如果要让 10pp **显著**，题目规模需要扩到 **≥60 题**（60 题时 10pp = 6 题翻转，正好达到 McNemar 最小显著阈值），建议 v2 扩到 60–100 题。
4. 本套 v1 的定位是**快速 POC-2 定向**（rerank 有没有用、往哪个方向调），**不是**最终验收证据。
