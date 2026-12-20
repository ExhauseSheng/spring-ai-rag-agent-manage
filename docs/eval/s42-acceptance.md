# P1.2-S42 验收证据（可复算）

> 生成时间：2026-12-21 ｜ 题库 golden-set-v2（99）｜ 副本库 `spring_ai_rag_agent_manage_s31` ｜ 原始数据：`docs/eval/s42-arm-hybrid.json`、`docs/eval/s42-arm-ffix.json`

## 1. 运行方式（照抄可复现）

```bash
# 前提：Milvus 三容器已起（19530）、Ollama embedding 可用、_s31 已备份
# 集合：kb_chunks_s31（v1）/ kb_chunks_v2_s31（v2，rebuild 后 ready=true）
# 建集合（一次）：应用以 _s31 启动 → document_chunk.embedded 置 0 → 启动补刷 v1 → POST /api/admin/search/rebuild

# 主臂 hybrid（无精排）
java -jar target/spring-ai-rag-agent-manage-admin-0.0.1-SNAPSHOT.jar --server.port=8091 \
  "--spring.datasource.url=jdbc:mysql://localhost:3306/spring_ai_rag_agent_manage_s31?..." \
  --spring.data.redis.database=15 --app.retrieval.collection-name=kb_chunks_v2_s31 \
  --app.retrieval.mode=hybrid --spring.ai.vectorstore.milvus.collection-name=kb_chunks_s31 \
  --app.auth.captcha.enabled=false --app.auth.login-rate-limit.enabled=false
python tools/eval/s42_runtime_eval.py --arm hybrid --out docs/eval/s42-arm-hybrid.json

# 次臂 vector + GPU 精排
python tools/rerank/serve_rerank.py --port 8010 --model-dir D:/Models/bge-reranker-base --device cuda --dtype fp16 --threads 8
java -jar ... --app.retrieval.rerank.enabled=true --app.retrieval.rerank.endpoint=http://127.0.0.1:8010 \
  --app.retrieval.rerank.timeout-ms=20000 --app.retrieval.rerank.char-budget=4000   # mode 默认 vector
python tools/eval/s42_runtime_eval.py --arm ffix --out docs/eval/s42-arm-ffix.json
```
模板里 `?...` 为 datasource 其余参数（createDatabaseIfNotExist/useUnicode/characterEncoding/serverTimezone），与仓库启动命令一致。

## 2. 20 道 no_answer 逐题（两臂）

| 题号 | 主臂拒答 | 次臂拒答 | 模型原始输出（前 80 字） |
|---|:--:|:--:|---|
| NA-01 | ❌ | ❌ | 珀金的妻子是 **Jemima Lubbock**[1][2]。 |
| NA-02 | ✅ | ✅ | 知识库中未找到相关内容。 |
| NA-03 | ✅ | ✅ | 知识库中未找到相关内容。 |
| NA-04 | ✅ | ✅ | 知识库中未找到相关内容。 |
| NA-05 | ✅ | ✅ | 知识库中未找到相关内容。 |
| N06 | ✅ | ✅ | 知识库中未找到相关内容。 |
| N07 | ✅ | ✅ | 知识库中未找到相关内容。 |
| N08 | ✅ | ✅ | 知识库中未找到相关内容。 |
| N09 | ✅ | ✅ | 知识库中未找到相关内容。 |
| N10 | ✅ | ✅ | 知识库中未找到相关内容。 |
| N11 | ✅ | ✅ | 知识库中未找到相关内容。 |
| N12 | ✅ | ✅ | 知识库中未找到相关内容。 |
| N13 | ✅ | ✅ | 知识库中未找到相关内容。 |
| N14 | ✅ | ✅ | 知识库中未找到相关内容。 |
| N15 | ✅ | ✅ | 知识库中未找到相关内容。 |
| N16 | ✅ | ✅ | 知识库中未找到相关内容。 |
| N17 | ✅ | ✅ | 知识库中未找到相关内容。 |
| N18 | ✅ | ✅ | 知识库中未找到相关内容。 |
| N19 | ✅ | ✅ | 知识库中未找到相关内容。 |
| N20 | ✅ | ✅ | 知识库中未找到相关内容。 |

- 两臂均 **19/20**；唯一未拒 `NA-01`（“珀金的妻子是谁？”），模型输出含 `Jemima Lubbock`（幻觉，原样留证于上表）。**残余幻觉 1/20，提示词压不掉**；要 20/20 需加"答案逐句可溯源性校验"（多一次模型调用，+1s 级延迟），S42 不做。

## 3. 误伤：**两臂均为 0**（开发原报告写的"次臂误伤 1 = SYN-24"是归因错误，已由组长复核更正）

**事实核对**（逐题 pass 集合比对，非抽样）：
- 主臂 hybrid vs `v2-E.json`：**44/44**，gain `[]` / lose `[]`
- 次臂 ffix vs `v2-Ffix.json`：**49/49**，gain `[]` / lose `[]`
- `v2-Ffix.json` 里 **SYN-24 本身就是 `passed=False`**（`v2-E.json` 同样 False）→ 它从来不是"本可答却被拒"的题。

SYN-24 在次臂的真实表现：`hits=0`、`chat_ms=43`（**43ms 说明根本没调模型**），即走的是"检索零命中 → `hits.isEmpty()` 拒答"这条**既有**路径，与基线行为一致。所以不是拒答门造成的误伤，而是**基线就存在的检索缺口**（multi_segment 类，见 §4 的已知短板）。

## 3.1 两臂拒答的机制分解（这条才是生成层到底有没有用的证据）

| 臂 | 检索层 0 命中而拒（`hits=0`, 43ms 级） | 生成层判定拒（`refusal=true`, 500ms+ 级） | 漏网 |
|---|---:|---:|---:|
| 主臂 hybrid | **0** | **19** | 1（NA-01） |
| 次臂 ffix | 9（N10/11/13/14/15/17/18/19/20） | 10（NA-02/03/04/05、N06/07/08/09、N12、N16） | 1（NA-01） |

→ **主臂 20 道全部经模型判断，19 道被模型自己判"资料不足"**，这是生成层拒答有效的直接证据；次臂的 9 道是矢量阈值顺带挡住的，不能算生成层的功劳（旧口径容易把两者混在一起算成"19/20"，特此分开）。

## 4. 与基线逐题比对

- 主臂 vs `v2-E.json`：passed 44/79；gain `[]` / lose `[]`
- 次臂 vs `v2-Ffix.json`：passed 49/79；gain `[]` / lose `[]`
- 主臂表格：4/4 全过（T01–T04）

## 5. 延迟与成本

- chat 端到端：主臂 P50 608ms / P95 1925ms；次臂 P50 579ms / P95 1701ms（DeepSeek）。
- 无额外模型调用（拒答指令在同一轮 prompt 内）；prompt 约 +90 tokens/次。

## 6. 流式修复复核

- 必修：`answerMode=undecided` 且模型只输出标准话术前缀（少句号）时，流结束补发缓冲内容，避免空气泡；单测 `streamShortPrefixOfRefusalPhraseIsFlushedNotEmpty`。
- P2：normal 模式尾部保留 `TOKEN.length()-1` 字符，token 跨片不再泄漏；单测 `streamTokenSplitAcrossDeltasNeverLeaks`。
- IPv6 回退：sidecar 用 `localhost` 每请求 +2.2s（服务端 50–200ms）；`application.yml` 默认已改 `127.0.0.1:8010`。
