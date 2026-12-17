# P0 向量-only 检索质量基线（golden-set-v1）

## 结论

| 指标 | 数值 |
|---|---:|
| Recall@5 | **0.64**（16/25） |
| MRR@5 | **0.3913** |
| nDCG@5 | **0.4533**（S17 口径修正；旧口径 0.4860） |
| 正确拒答率 | **0.00**（0/5） |
| 单题延迟 P50 / P95 | **46.5 ms / 82.5 ms**（含首次请求 3679 ms） |

口径一句话：对 30 题逐题调用现有 `POST /api/knowledge-bases/{kbId}/recall-test`，只传 `question`，由该库 `kb_qa_config` 的真实 topN/threshold 生效；无答案题单独按「top5 命中数为 0」计算正确拒答率。

## 运行方式

```powershell
cd spring-ai-rag-agent-manage-admin
$env:SERVER_PORT="8089"
$env:SPRING_PROFILES_ACTIVE="local"
$env:APP_AUTH_CAPTCHA_ENABLED="false"   # 仅为评测脚本免验证码，不改变召回参数
mvn -o spring-boot:run

cd ..
python tools/eval/run_baseline.py --base-url http://localhost:8089
```

种子数据：主库 `spring_ai_rag_agent_manage`（local profile）；`tools/eval/verify-golden.js` 校验 27/27 span、25/25 chunk 均在库中。

## P0 真实配置

| 知识库 | topN | threshold |
|---|---:|---:|
| 雅思专享知识库 | 5 | 0.50 |
| M2测试库A | 6 | 0.60 |
| 测试库A | 8 | 0.50 |

## 按难度分层

| 难度 | Recall@5 | MRR@5 | nDCG@5 |
|---|---:|---:|---:|
| direct（8 题） | 0.875 | 0.5938 | 0.6615 |
| paraphrase（9 题） | 0.6667 | 0.3556 | 0.4345 |
| table（4 题） | 0.2500 | 0.1250 | 0.1577 |
| multi_doc（4 题） | 0.5000 | 0.3333 | 0.3750 |
| no_answer（5 题） | 正确拒答率 0.00 | — | — |

## 判定口径

- **Recall@5**：expected span 全部出现在 top5 命中内容中即命中；`match_mode=any` 任一 span 命中即可，`match_mode=all` 要求全部 span 命中。
- **MRR@5**：取首个命中 span 的 rank 倒数。
- **nDCG@5**：二值相关，**同一 span 只在首次出现的 rank 计一次分**（P1.1-S17 口径修正，见 `joint-g1g2-v2.md`「指标口径修正记录」）；IDCG 按 expected span 数量（any 模式按 1）截断到 5，nDCG = min(DCG/IDCG, 1)。
- **正确拒答率**：top5 命中数为 0 即正确拒答。
- **延迟**：每题一次 HTTP 请求的墙钟 ms，含 JSON 解析。

## 观察到的短板（不改代码，仅记录）

- 表格题最弱（4 题仅 1 中），向量语义对表格行/答案速查表结构不敏感。
- 5 道 no_answer 题全部召回了 1-2 条高分干扰项，P0 无 rerank 时拒答率为 0。
- 多文档题受 top5 截断影响明显，两篇文档的目标分段难以同时进入 top5。

