# golden-set-v2（修订版，S30）

> 日期：2026-12-19 ｜ 状态：S30 修订完成（未运行评测） ｜ `golden-set-v1.json` 未改动

## 1. 最终构成（99 题）

| 类别 | 题数 | ID | 说明 |
|---|---:|---|---|
| v1 保留 | 29 | `D*/P*/T*/M*/MKB-02/NA-*` | 原题内容保留；**MKB-01 按 S30 删除**；M01 按必修降级（见 §2） |
| 新增·同义改写 | 30 | `SYN-01`–`SYN-30` | 与命中 chunk 原文 LCS 最大 3 字（<4） |
| 新增·跨段/跨文档多跳 | 25 | `MH-01`–`MH-25` | 每题 2 span，落在 **≥2 个不同 chunk** |
| 新增·应拒答 | 15 | `N06`–`N20` | `expected_spans=[]`，逐题检索复核 |
| **合计** | **99** | | 原计划 100，删 MKB-01 后 99 |

按 `difficulty`（含 v1）：`direct 8 / paraphrase 39 / table 4 / multi_doc 14 / multi_segment 13 / probe 1 / no_answer 20`。

其中：
- `multi_doc` = **14**（真跨文档；判据：两条 span 所在 chunk 的 `doc_id` 不同）。含 v1 M01/M02 与新增 12 条。
- `multi_segment` = **13**（同文档跨 chunk）。
- `probe` = **1**（MKB-02，kb 隔离探针，**不计入 Recall 门槛统计**）。
- `lookup_table` 标签 = **5**（T01–T04、M01）。

## 2. S30 必修项 before → after

### 2.1 MKB-01（删除）
- **Before**：span「第一步：安装 Java 21」命中 **263 个 chunk**，其中 253 个来自同一文档的 250 份重复内容，区分度≈0；与 MKB-02 同题同 span。
- **After**：**删除**。总题数 100→99；该 span 不再作为普通题出现（仅在 MKB-02 探针中保留）。

### 2.2 MKB-02（保留为探针）
- **After**：`difficulty=probe`，`tags=[probe,v1]`，`notes` 写明「kb 隔离探针：单 chunk 文档必中，仅验证 kb_id 过滤；**不计入 Recall 门槛统计**」。
- 其 span 仍是全语料命中 263 的「第一步：安装 Java 21」，这是探针语料的预期属性；不作为质量题统计。

### 2.3 MH-20（消除同 chunk 伪多跳）
- **Before**：span `parallax angle` 与 `measure the Sun's distance to 1 part in 500` **同时出现在 chunk 2133426893375483913**，单段即可答。
- **After**：MH-20 改为「搜寻项目分为几部分；无定向搜寻以什么灵敏度监测全天空？」span 为
  - `The project has two parts`（chunk 2133426858260770822）
  - `monitoring all of space with a lower sensitivity`（chunk 2133426858260770823）
  两条 span 分属不同 chunk；`difficulty=multi_segment`；notes 标「相邻切分，难度接近单跳」。

### 2.4 M01（降级为定位题）
- **Before**：题干「哪篇更多、各几题」需要 T2P2 Q25（1 题）与 T2P3 Q34/Q36（2 题）三行；原 span 只含 Q25/Q34，缺 Q36；且 Q34 span 与 T03 共用。
- **After**：**降级为定位题**（不改计数口径地硬凑会破坏 span 唯一性）：
  - 题干：`《剑9》T2P2 第25题与 T2P3 第36题在答案速查表中的答案分别是什么？`
  - spans：`| 25 | TRUE/FALSE/NOT GIVEN | NOT GIVEN |` + `| 36 | 判断 | NOT GIVEN |`
  - tags 增加 `lookup_table`；notes 写明降级理由（原计数题需 Q25/Q34/Q36，会与 T03 共用 span；放弃“哪篇更多”的计数结论）。

### 2.5 答案速查表标注
- T01–T04、M01 全部打 `lookup_table` 标签；md 明确：这 5 题测的是「能否召回答案速查表」，与原文事实题分开解读。

## 3. 独立性（唯一 span）

- **唯一 span 数 / 总 span 数 = 106 / 106（1:1，duplicates=0）**。
- 同义题与多跳题无共享 span：28/30 与 12/25 的旧重叠已全部拆开。
- **≥5 chunk 命中的 span 归零**：除 **MKB-02 探针（263）** 外，其余 span 命中数全部 <5（最高为 v1 重叠切分 3 个 chunk）。
- 35 条 span 因重叠切分/重复样例命中 >1 chunk（新增 26/80）；每条至少命中 1 个 chunk，多跳题已验证存在 ≥2 chunk 组合。若后续要求「严格只命中 1 个 chunk」，需在 schema 增加 `expected_chunk_id`（当前未加）。
- v1 的 P01/P04/P08 历史问法与原文 LCS≥4，按“v1 原样保留”不纳入新同义题 <4 门槛；新增 30 条全部 <4。

## 4. 多跳口径诚实化

判据：以 span 所在 chunk 的 `doc_id` 是否相同区分。

| 类型 | 数量 | 含义 |
|---|---:|---|
| `multi_doc` | 14 | 真跨文档（含 v1 M01/M02 + 新增 12） |
| `multi_segment` | 13 | 同文档跨 chunk |
| `probe` | 1 | MKB-02，不属于多跳统计 |

- 相邻切分（seq 差 ≤4）的 7 道题已在 notes 标注「相邻切分，难度接近单跳」：`MH-10 / MH-12 / MH-14 / MH-19 / MH-20 / MH-21 / MH-25`。
- 多跳题全部通过「span 落在 ≥2 个不同 chunk」校验。

## 5. 自检输出（`tools/eval/verify_golden_v2.py`）

```text
total questions: 99
by difficulty: {'direct': 8, 'paraphrase': 39, 'table': 4, 'multi_doc': 14, 'probe': 1, 'no_answer': 20, 'multi_segment': 13}
span hit: 106/106 (100.0%)
unique spans: 106/106 (duplicates: 0)
span missing: 0
avg span length: 49.1 chars
question length min/avg/max: 8/25.4/66
question length buckets: {'20-39': 64, '<20': 28, '40-59': 6, '60+': 1}
paraphrase LCS max: 3 (<4 required); failures: 0
multi_doc: 14  multi_segment: 13
lookup_table tagged: 5  probe tagged: 1
multi-hop distinct-chunk failures: 0
no-answer high(top1>=0.65): 0
RESULT: PASS
```

## 6. 拒答题复核（新增 15 题）

检索口径：vector、topN=20、threshold=0。新增 15 题 top1 最高 **0.640（N12）**，全部 <0.65；逐题原因：

| ID | 问题 | top1 | 缺失答案说明 |
|---|---|---:|---|
| N06 | 珀金的子女分别叫什么名字？ | 0.541 | 无子女信息 |
| N07 | 珀金的去世年份和死因是什么？ | 0.540 | 无去世/死因 |
| N08 | SETI 计划在 2024 年的年度预算是多少？ | 0.563 | 无 2024/新预算 |
| N09 | 中国的 FAST 射电望远镜参与了哪次地外信号探测？ | 0.590 | 只有 fast=不褪色 |
| N10 | 2024 年诺贝尔文学奖得主是谁？ | 0.387 | 不覆盖 |
| N11 | 加拉帕戈斯象龟的平均寿命是多少年？ | 0.423 | 无加拉帕戈斯/寿命 |
| N12 | 听觉研究是在新西兰哪座城市完成的？ | 0.640 | 有新西兰/听觉，无城市名 |
| N13 | Gregory Berns 的出生日期是哪一天？ | 0.347 | 仅提及作者名 |
| N14 | 《物种起源》首次出版于哪一年？ | 0.354 | 不覆盖 |
| N15 | 该知识库平台支持的最大上传文件是多少 MB？ | 0.371 | 无平台参数 |
| N16 | 剑9 T2P1 的作者是谁？ | 0.526 | 无作者姓名 |
| N17 | 雅思考试报名费是多少？ | 0.396 | 不覆盖 |
| N18 | 奥运会男子百米冠军的纪录是多少？ | 0.305 | 不覆盖 |
| N19 | 深海鮟鱇鱼的寿命有多长？ | 0.370 | 仅栖息/发光描述 |
| N20 | 詹姆斯·韦伯空间望远镜的发射日期是什么？ | 0.414 | 不覆盖 |

> v1 NA-03（深海鮟鱇天敌）top1=0.708，属历史题保留（主题相邻但无天敌），不计入新增 15 题门槛。

## 7. 导入验证（副本库 `_s28`）

- 删除旧 `golden-set-v2` 副本行后重新导入：返回 `cases=99`；`eval_case` 合计 **106 条 span**。
- `MKB-01` 不存在；`MKB-02` `difficulty=probe`、span 仅「第一步：安装 Java 21」；`M01` 为 Q25+Q36 两行；`MH-20` 为两个不同 chunk 的事实；`SYN-29` 使用唯一的长句 span。

## 8. 边界与遗留

1. **v1 30 题**：`golden-set-v1.json` 字节未动；v2 中 MKB-01 删除、M01 降级、MKB-02 探针化是 S30 必修项的唯一例外。
2. **span 多命中**：35 条（新增 26）因重叠切分/重复样例命中 >1 chunk；每条至少 1 个，多跳组合已验证。若要求严格唯一 chunk，需加 `expected_chunk_id`。
3. **≥5 chunk**：仅 MKB-02 探针，已明确不计门槛；其余 span 均 <5。
4. **N12** 为 topic-adjacent 最高分 0.640：相关但无答案，已人工核对；若需更保守可把阈值降到 0.60 并替换该题。
5. 自检脚本已更新以检查 `multi_segment` 与唯一 span（仅测试工具，未改应用代码）；本单未运行评测、未盲审。
6. 造题读取 live 库仅 SELECT；导入/自检在副本库 `_s28`；未触碰 8088/5173。