# P1 POC 实测报告（Milvus BM25 / Rerank CPU / OCR / 流式 / 零成本 / DeepSeek 端到端）

- 日期：2026-12-17
- 环境：RTX 3060 Laptop 6GB（6144 MiB）、Ryzen 7 5800H 16 线程、15.8GB RAM；Milvus v3.0.6、Ollama（qwen3:8b / qwen2.5vl:7b / qwen3-embedding:0.6b）、MySQL 8.0.46、Redis 8.10.3；`LLM_PROVIDER=deepseek`、`DEEPSEEK_API_KEY` 已配置（未打印/未落盘）。
- 约束：零新增成本（除既有 DeepSeek token 费）；不碰生产 collection `kb_chunks`；不改 `src/`、pom、package.json；模型/venv 在 `%TEMP%/p1poc`，脚本在 `tools/poc/`。
- 样本限制：OCR 为 5 张合成“扫描感”图片（含表格/中英混排/密集文本，带轻微噪声）；无真实扫描 PDF，真实件需 P1 用客户样本复测。
- 收敛口径：POC-2 只测 CPU（v2-m3 主、base 备选；砍 GPU 路线与 DeepSeek LLM-as-reranker）；POC-3 主线 PaddleOCR，qwen2.5vl 5 页全跑对照（主看 page1/page3）；POC-4 增加 DeepSeek 数字；新增 POC-6（DeepSeek 真实问答链路）。

## 结论先行（6 行）

1. **G1 混合检索**：Milvus 3.0.6 新建 collection 可用 BM25（中文 analyzer + sparse BM25 function），5000 行 BM25/向量/混合 P95 = 5.56/5.93/5.45ms；**已有 collection 不能热加 function 字段**（StorageV3 未启用），必须新建 collection + 回填；1000 条重嵌入+重建 19.47s，外推 50 万段 2.7h；**G1 = L**，可在 P1.1 带迁移子任务交付。
2. **G2 Rerank（仅 CPU）**：v2-m3 P50/P95 = 1929.7/2182.6ms、RSS 3.0GB、CPU≈979%、top20 重排；base P50/P95 = 591.4/718.6ms、Recall@5 均为 1.0（合成基线 0.3；**合成集已饱和，不代表真实提升**）。**base 低于 800ms 判断线，建议默认 base**；v2-m3 超 800ms，若真实评测证明质量显著更好，再评估搬 GPU（问答已走 DeepSeek，qwen3:8b 不再常驻，6GB 显存理论可容纳 embedding 0.6GB + v2-m3 FP16≈1.14GB；GPU 延迟未测）。
3. **POC-3 OCR**：PaddleOCR 3.8.0 CPU 文本准确率 **3/5 页 1.0（page1/2/4）**、表格页 token 0.9474、密集页 0.9989；24.2–34.2s/页、RSS≈570MB、**不需要 GPU**（并发未实测）；表格默认只出单元格文本、不还原结构（需 PP-StructureV3）。qwen2.5vl 5 页对照（主看 page1/page3）：表格 Markdown 正确，但占 5.5GB GPU（余 455MB），不能与问答并发。**中文扫描件文本够用；表格结构是缺口**。
4. **G8 流式**：Spring AI 2.1.0 `ChatClient.stream()` 存在，reactor-core 3.9.0 已在 classpath（零新增依赖）；SessionMemoryAdvisor/SessionTurnAdvisor 支持 `adviseStream`，历史注入/落库/压缩不丢；后端 `SseEmitter` + Flux，前端复用既有 fetch 通道 + `res.body.getReader()`（JWT 走 header）。**成本 S**。**生产默认 `deepseek-chat` 别名实测 non-thinking：首 token 224–429ms、完整 469–800ms**（若改配 `deepseek-flash` 须显式关 thinking，否则延迟/token 翻倍）；本地 qwen3:8b（非生产默认）think=false 热首 token 0.068–0.080s/冷 17.3s；若切本地模型必须 `think=false` 或单独流式 thinking（think=true 首答案 14.3s，仅适用本地 qwen3:8b）。
5. **POC-6 DeepSeek 端到端**：5 次真实问答（5 chunks，prompt 647–1009 tokens + 48–74 completion tokens）：embedding 29–49ms、Milvus 4.4–6.0ms、DeepSeek 首 token 224–429ms、完整 469–800ms；**叠加模拟 rerank P95 718.6ms 后总首 token 996–1186ms、总完整 1242–1557ms**；单次成本 **谷时 $0.0000506–$0.0000829 / ¥0.00036–¥0.00060**、**峰值 $0.0001012–$0.0001657 / ¥0.00073–¥0.00119**（cache hit 67.8%–79.7%，已按 hit/miss 分档重算）。**NFR P95≤5s 在 DeepSeek 链路下成立**；流式不是满足 5s 的硬性必需，而是首字体验/长答案/本地回退保险（用户已提前，仍值得 P1.1 做）。
6. **POC-5 零成本红线**：G1–G15 全本地可得；禁云 rerank/云 OCR/云向量/托管 ES/商业连接器平台/新硬件；**DeepSeek OCR API 可用但按文件/页计费、违反零成本，默认不启用**（本地替代 PaddleOCR / qwen2.5vl）。修订排期 **P1.1 8–9 周 / P1.2 9–11 周 / P1.3 7–9 周 = 24–29 周**，在 22–30 周内。

---

## POC-1：Milvus BM25/全文检索 + schema 迁移 + 重建耗时

### 1.1 结论

- Milvus v3.0.6 **支持** BM25：`FunctionType.BM25` + `SPARSE_FLOAT_VECTOR` + `SPARSE_INVERTED_INDEX/BM25`，`analyzer_params={"type":"chinese"}` 中文分词可用，查询中文/英文均命中。
- 新建 collection 可正常启用；5000 行下 BM25/向量/混合 P95 均 4–6ms，混合 RRF 几乎不增延迟。
- **已有 collection 不能热加 BM25 function 字段**：`add_function_field` 报 `StorageV3; enable common.storage.useLoonFFI: invalid parameter`；`add_collection_field` 可加 nullable text 字段（0.017s），回填 text 1000 条 0.181s，但 function 加不上。**当前部署必须新建 collection 并回填数据**。
- 1000 条全量重嵌入 + 新 collection 插入/建索引/load = **19.467s**；按 5 万文档 × 10 段 = 50 万段线性外推 **约 2.7h**（含 Ollama `qwen3-embedding:0.6b` 批量 16）。若复用旧向量只重插入/索引，1.694s/1000 条外推约 14min（**未实测**，建议 P1 POC 补测）。
- **G1 成本修正：M → L**（检索代码 M + 新 collection/回填/双写/切流/回滚 L）。**可在 P1.1 一并交付**，需独立迁移子任务和 2.7h 全量重嵌入窗口（或复用向量缩短）。
- 零成本：满足（Milvus 自带 BM25；无需 ES/OpenSearch 许可费）。

### 1.2 实测数字（脚本实跑原始输出）

```json
{
  "insert_5000_s": 2.496,
  "bm25_5000": {"p50_ms": 4.155, "p95_ms": 5.563, "min_ms": 3.196, "max_ms": 6.161},
  "vector_5000": {"p50_ms": 3.945, "p95_ms": 5.928, "min_ms": 2.995, "max_ms": 7.766},
  "hybrid_5000": {"p50_ms": 4.757, "p95_ms": 5.45, "min_ms": 3.626, "max_ms": 6.981},
  "add_text_field_s": 0.017,
  "backfill_text_1000_s": 0.181,
  "add_function_field": "MilvusException: (code=1100, message=adding a function field requires StorageV3; enable common.storage.useLoonFFI: invalid parameter)",
  "reembed_1000_s": 17.773,
  "insert_index_load_1000_s": 1.694,
  "rebuild_total_1000_s": 19.467,
  "extrapolate_500k_chunks_hours": 2.7
}
DROPPED_POC_COLLECTIONS poc_bm25_1797487527 poc_migrate_1797487527 poc_rebuild_1797487527
```

| 指标 | 结果 |
|---|---|
| 5000 行插入（含 1024d 向量） | 2.496s |
| BM25 单路 P50 / P95（100 次 top20） | 4.155 / 5.563ms |
| 向量单路 P50 / P95 | 3.945 / 5.928ms |
| 混合 RRF k=60 P50 / P95 | 4.757 / 5.450ms |
| 中文分词 | `analyzer_params={"type":"chinese"}` 可用；“安装包/报销”命中 |
| 加 text 字段 / 回填 text（1000 条） | 0.017s / 0.181s |
| 加 BM25 function 字段 | 失败（StorageV3 错误原文见上） |
| 1000 条重嵌入 | 17.773s |
| 1000 条插入/索引/load | 1.694s |
| 1000 条全量重构合计 | 19.467s |
| 外推 50 万段 | 2.7h |
| 集合清理 | 3 个 `poc_*` 已 drop；`list_collections()` 无 `poc_*`，生产 `kb_chunks` 未触碰 |

### 1.3 对 P1 排期/架构的影响

- 新 collection schema：`id INT64`、`text VARCHAR(2000) enable_analyzer=true analyzer_params={"type":"chinese"}`、`vector FLOAT_VECTOR(1024)`、`sparse SPARSE_FLOAT_VECTOR`（function output）+ BM25 function + `SPARSE_INVERTED_INDEX/BM25` + 向量 AUTOINDEX/COSINE。
- 迁移路径：新建 `kb_chunks_v2` → 从 MySQL 读 text/metadata + 重嵌入或复制旧向量 → 双写/回填 → 校验 → 切流（`retrieval.active_collection`）→ 保留 v1 一个迭代回滚。
- 不新建 collection 的替代：启用 Milvus `common.storage.useLoonFFI` 后热加 function 字段（**未验证**，需改/重启 Milvus，不建议 P1 依赖）。
- 复现命令：`C:/Users/AslanLin/AppData/Local/Temp/p1poc/venv/Scripts/python.exe tools/poc/poc1_milvus_bm25.py`

---

## POC-2：Rerank（收敛为 CPU 主线）

### 2.1 结论

- **CPU 两条路线实测**：`bge-reranker-base` P95 **718.6ms**、`bge-reranker-v2-m3` P95 **2182.6ms**；两者合成集 Recall@5 均 1.0（基线 0.3，已饱和）。
- **判断线 <800ms**：**base 满足（718.6ms）**，可作默认；**v2-m3 超线（2182.6ms）**，除非真实评测集证明其质量显著优于 base，否则不建议默认。
- **CPU 占用/内存（v2-m3 实测）**：RSS 从 261MB → 加载后 **2945.6MB** → 推理后 **3000.8MB**；推理时进程 CPU 约 **979%**（12 线程，约 10 核满载）。base 模型文件 1.1GB FP32、参数 278M，按比例预计 RSS≈1.5–2GB、CPU 占用低于 v2-m3（未单独采样）。
- **GPU 判断（不测，仅评估）**：问答改走 DeepSeek 后 qwen3:8b 不再常驻，6GB 显存里只有 embedding 0.6GB；v2-m3 FP16 权重≈1.14GB + CUDA 运行时，**理论上可装下**（0.6+1.14+开销 <6GB），预计 GPU 重排延迟远低于 CPU（量级 <100ms 级），但需安装 CUDA torch/GPU 推理服务（新增部署复杂度）；按收敛口径本次不测、不纳入 P1 默认。
- 零成本：满足（ModelScope 本地模型；CPU）。
- **G2 成本：M**（默认 base CPU；v2-m3 作可选/离线）。

### 2.2 实测数字（20 题合成集，每题 1 金标+19 干扰；100 次 top20 重排）

| 模型 | 参数 | 加载 | top20 P50 | top20 P95 | min/max | Recall@5 | 基线 Recall@5 | 设备 |
|---|---|---|---|---|---|---|---|---|
| `bge-reranker-base` | 278.0M | 6.77s | 591.4ms | **718.6ms** | 513.7 / 833.3ms | **1.0** | 0.3 | CPU 12 线程 |
| `bge-reranker-v2-m3` | 567.8M | 5.21s | 1929.7ms | **2182.6ms** | 1699.2 / 2575.4ms | **1.0** | 0.3 | CPU 12 线程 |

**v2-m3 CPU/RSS 补充实测（`tools/poc/poc2_mem_probe.py`）**：

| 指标 | 结果 |
|---|---|
| 加载耗时 | 7.77s |
| RSS（加载前 / 加载后 / 推理后） | 261.2 / 2945.6 / 3000.8 MB |
| 推理时进程 CPU | ≈979%（12 线程） |
| top20 P50 / max | 2101.7 / 2271.1ms |

> 合成集两模型均到 1.0，无法判断真实质量差异；P1 需用真实评测集比较 base vs v2-m3。模型权重 FP32：base≈1.11GB、v2-m3≈2.27GB（ModelScope 下载文件）。

### 2.3 对 P1 排期/架构的影响

- 默认 `bge-reranker-base` CPU，top20 批量；超时建议 800–1000ms（base P95 718.6ms；若设 300ms 会频繁降级）。
- v2-m3 作可选：真评测显示质量显著更好时再切；若走 CPU 需接受 2.18s 延迟（加 DeepSeek 仍可能 <5s，见 POC-6），或按上面的 GPU 判断另做（P1 不做）。
- 缓存 `(queryHash, chunkIds)` 可降低重复查询延迟；P1.1 建议加一级缓存。
- 线程：12 线程会吃满 ~10 核，需限制并发重排（如 1–2 并发）避免饿死解析/问答；可在 sidecar 里串行队列。
- 复现命令：
  ```bash
  # 1) 先下载模型（ModelScope；base≈1.1GB、v2-m3≈2.3GB FP32；HF 被墙不用）
  python -c "from modelscope import snapshot_download; snapshot_download('BAAI/bge-reranker-base', cache_dir=r'C:\\Users\\AslanLin\\AppData\\Local\\Temp\\p1poc\\models'); snapshot_download('BAAI/bge-reranker-v2-m3', cache_dir=r'C:\\Users\\AslanLin\\AppData\\Local\\Temp\\p1poc\\models')"
  # 2) 运行
  C:/Users/AslanLin/AppData/Local/Temp/p1poc/venv/Scripts/python.exe tools/poc/poc2_rerank.py
  C:/Users/AslanLin/AppData/Local/Temp/p1poc/venv/Scripts/python.exe tools/poc/poc2_mem_probe.py
  ```
  （下载后路径为 `<cache>/models/BAAI--<model>/snapshots/*`；POC 后临时模型已删除释放 C 盘）

---

## POC-3：OCR（主线 PaddleOCR，qwen2.5vl 5 页对照）

### 3.1 结论

- **PaddleOCR 3.8.0（CPU，PP-OCRv6_medium，`enable_mkldnn=False`）在中文扫描件文本上效果够用**：**3/5 页字符准确率 1.0（page1/2/4）**，表格页 token 0.9474、密集页 0.9989；单页 **24.2–34.2s**，RSS **447→570MB**，**不占 GPU**（**并发未实测**，见 L158 CPU 争抢）；10 页 PDF 约 5 分钟（可接受为异步任务）。
- **表格是 PaddleOCR 默认 pipeline 的缺口**：只输出单元格文本（按阅读顺序，token 准确率 0.9474），不还原行列结构；需另测 **PP-StructureV3** 表格模型（本次未测）。
- **qwen2.5vl:7b 对照（5 页全跑；主看 page1/page3）**：page1 中文 25.37s、字符准确率 0.9573（因输出额外 Markdown `|`）；page2 18.65s、1.0000；page3 表格 14.86s，**Markdown 表格 4×4 全对**；page4 发票 17.48s、0.8582（多出 1 个“某”+分隔符）；page5 密集 28.49s、1.0000；首请求含模型加载 168.21s；运行后占用 **5540 MiB GPU（总 6144，余 455MiB）** → **做 VLM OCR 时问答模型无法同时驻留 GPU**，不能作为并发默认。
- **是否需要 GPU**：PaddleOCR CPU 可以接受（异步慢，约 30s/页，不抢 GPU）；如果要求表格结构，需补 PP-StructureV3（CPU 也可能较慢）或用 VLM 在 GPU 空闲时顺序处理。
- 零成本：满足（PaddleOCR + ModelScope 模型；qwen2.5vl 已在本机）。
- **G10 成本：M–L**（PaddleOCR 服务 + 表格结构化待补测）；**G13 队列必须同迭代**；按用户优先级 **G10+G13 上移 P1.2**。

### 3.2 实测数字（5 张合成扫描样张）

**PaddleOCR（CPU，PP-OCRv6_medium，`enable_mkldnn=False`）**

| 样张 | 单页耗时 | 字符/单元格准确率 | 结构 | RSS |
|---|---|---|---|---|
| page1 中文 | 29.71s | 1.0000 | 纯文本正确 | 565.6MB |
| page2 中英混排 | 30.22s | 1.0000 | 纯文本正确 | 568.7MB |
| page3 表格 | 25.62s | 0.9474（含标题/单元格 token） | **无 Markdown 结构**，逐单元格文本 | 563.6MB |
| page4 发票 | 24.20s | 1.0000 | 纯文本正确 | 566.0MB |
| page5 密集文本 | 34.23s | 0.9989（1 字符差） | 纯文本正确 | 562.9MB |
| 初始化 | 4.01s | — | — | 447.3MB（加载前） |
| page1 热运行 | 29.79s | — | — | 569.6MB |

**qwen2.5vl:7b（Ollama GPU，5 页全跑；主看 page1/page3）**

| 样张 | 单页耗时 | 结果 | 显存 |
|---|---|---|---|
| 首次请求（含模型加载） | 168.21s | — | — |
| page1 中文 | 25.37s | 字符准确率 0.9573（多出 Markdown `|`） | — |
| page2 中英混排 | 18.65s | 字符准确率 1.0000 | — |
| page3 表格 | 14.86s | **Markdown 表格正确（4 行×4 列）** | 运行后 5540/6144 MiB，余 455MiB |
| page4 发票 | 17.48s | 字符准确率 0.8582（多出 1 个“某”+分隔符） | — |
| page5 密集文本 | 28.49s | 字符准确率 1.0000 | — |

> PaddleOCR 必须 `enable_mkldnn=False`：否则 Paddle 3.3.1 + oneDNN 报 `ConvertPirAttribute2RuntimeAttribute not support [pir::ArrayAttribute<pir::DoubleAttribute>]`。模型源：`PADDLE_PDX_MODEL_SOURCE=modelscope`（PP-OCRv6_medium_det/rec 从 ModelScope 拉取，位于 `~/.paddlex/official_models`）。

### 3.3 对 P1 排期/架构的影响

- P1.2 默认 OCR：无文本层/文本过短 → PDF 渲染成图 → PaddleOCR CPU → 合并文本/坐标 → 分段/向量化；由 G13 队列承载，失败重试/死信可见。
- 表格：P1.2 需 POC 验证 PP-StructureV3；若仍不达标，提供“VLM 顺序增强”开关（仅 GPU 空闲时；需显式卸载/换出 qwen3:8b，不能承诺并发）。
- 资源：PaddleOCR 进程约 570MB RAM，24.2–34.2s/页（16 线程），并发限制 1–2；真实扫描件准确率需客户样本验证（合成样本偏干净）。
- **CPU 争抢（新增风险）**：PaddleOCR 16 线程与 rerank 12 线程（≈979% CPU）在 16 线程 CPU 上会互相抢核，POC-3 的 24.2–34.2s/页是在无 rerank 并发下测的；生产并发时两边延迟都会退化。建议 OCR 并发限 1、Paddle 限 8 线程并降优先级；rerank 限 1–2 并发、超时 800–1000ms 自动降级；P1.2 做并发压测。
- 复现命令：
  ```bash
  C:/Users/AslanLin/AppData/Local/Temp/p1poc/venv/Scripts/python.exe tools/poc/poc3_make_ocr_samples.py
  PADDLE_PDX_MODEL_SOURCE=modelscope PADDLE_PDX_DISABLE_MODEL_SOURCE_CHECK=True \
  C:/Users/AslanLin/AppData/Local/Temp/p1poc/paddle-venv/Scripts/python.exe tools/poc/poc3_ocr_paddle.py
  C:/Users/AslanLin/AppData/Local/Temp/p1poc/venv/Scripts/python.exe tools/poc/poc3_ocr_qwen25vl.py
  ```

---

## POC-4：流式输出可行性（更新口径）

### 4.1 结论

- **Spring AI 2.1.0 原生支持**：`ChatClient.stream()` → `StreamResponseSpec`（`content(): Flux<String>`、`chatResponse()`、`chatClientResponse()`）；reactor-core 3.9.0 已在 compile classpath，**零新增依赖，不需要 WebFlux**。
- 应用是 Servlet MVC：后端走 **`SseEmitter` + 订阅 Flux**；**SessionMemoryAdvisor / SessionTurnAdvisor 已实现 `adviseStream`**，历史注入、本轮落库、异步压缩在流式路径照常生效。
- 前端复用既有 fetch 通道：`http.ts` 全站原生 `fetch` + `Authorization: Bearer` header；流式直接复用 fetch，加 `res.body.getReader()` + `TextDecoder` 解析 SSE，**JWT 天然走 header**，无需新增客户端库。
- **成本：S**（后端少量：新增 SSE 端点/Flux 桥接/错误与取消；前端少量：流渲染/停止；无新依赖）。不是 M。
- 深色风险只剩：**qwen3:8b thinking 首 token 14.3s**（默认 `think=false` 或单独流式 thinking）；SSE 经代理缓冲；客户端中断时的落库/取消；引用高亮。

### 4.2 实测数字（本地 qwen3:8b 与 DeepSeek 对比）

**本地 qwen3:8b（Ollama `/api/generate` stream，`think=false/true`）**

| 配置 | 首 thinking token | 首 response token | 总耗时（约 95 字） | token 间隔 P50 | token 间隔 P95 |
|---|---|---|---|---|---|
| 冷启动加载（warmup，think=false） | — | 17.343s | 20.81s | 53.5ms | 90.4ms |
| think=false 热 run1 | — | **0.080s** | 3.54s | 54.8ms | 64.0ms |
| think=false 热 run2 | — | **0.068s** | 3.53s | 56.0ms | 63.1ms |
| think=true 热 | 0.32s | **14.299s** | 17.04s | 56.0ms | 64.8ms |

**DeepSeek `deepseek-chat`（POC-6 真实链路，5 次问答，详见 POC-6）**

| 指标 | 结果（5 次） |
|---|---|
| 首 token（DeepSeek 自身） | 224.1–429.1ms（中位 359.1ms） |
| 完整回答（DeepSeek 自身） | 469.3–799.6ms（中位 555.0ms） |
| completion tokens | 48–74 |
| 平均 token 间隔（由 full/first/usage 推导） | 约 3.4–7.9ms/token（DeepSeek 按块下发，块间隔 3.2–7.9ms） |

> 模型识别口径：由 `GET https://api.deepseek.com/models` 返回的账号模型列表（仅 `deepseek-flash` / `deepseek-v4-pro`）以及 `deepseek-chat` 为 legacy 别名推断可得当前由 flash 提供服务（POC-6 脚本未记录响应顶层 `model`，下次运行会补记）；价格按 lead 给出的 `deepseek-chat` 官方单价计算（见 POC-6）。
> **生产默认 `LLM_PROVIDER=deepseek`，首 token/完整延迟以 DeepSeek 行为准（224–429ms / 469–800ms）；本地 qwen3:8b 数据仅适用于切换本地模型，且必须 think=false 或单独流式 thinking（think=true 14.3s 仅本地）。**

### 4.3 流式 + 引用/用量落点（步骤与阻塞点）

1. **检索/引用先算好**：检索、rerank（base CPU）、引用编号在调用模型前完成；流式开始时先发 `meta`（sessionId、引用列表/编号）事件，或结束时补 `citation` 事件；引用高亮由前端按 `ChatAnswer.Citation.content` 定位（当前 Citation 无 offset，P1 用查找式/引用抽屉即可，精确 offset 作为 P2）。
2. **Session 落库**：由 Session 顾问链的 `adviseStream` 负责，历史/压缩不丢；无需在流式代码里重复 append。
3. **用量/成本落库**：从 `stream().chatClientResponse()` 的 metadata 取 `Usage`（prompt/completion/total、cacheRead/Write），**流结束/中断时写 `qa_trace`/`usage_daily`**；客户端断开必须仍记录已完成用量并取消上游（`SseEmitter` 超时/onCompletion/onError）。
4. **审计**：问答链路目前没有审计钩子（`audit_log` 仅批量删除在用），流式不需要迁就旧审计；如需“问答审计”另在 P1 定义，不要假设已有。
5. **阻塞点/风险**：SSE 代理缓冲（Vite/Nginx 需关闭 `proxy_buffering`）、长连接超时、客户端中断清理、thinking 模型首 token（仅本地 qwen3:8b）、引用高亮定位。没有“Session 只在 call 生效”的问题。
6. **生产延迟预算（DeepSeek，POC-6 实测 + 模拟叠加 rerank）**：完整答案含 rerank **1.24–1.56s**、不含 rerank **0.52–0.84s**；首 token 含 rerank **1.00–1.19s**、不含 rerank **0.28–0.47s**；P95≤5s 成立。

**结论**：流式可做，成本 **S**；建议按用户优先级放 P1.1 与检索/评测并行。生产默认 DeepSeek 完整答案 <1s，流式不是满足 5s 的硬性必需，但它是首字体验、长答案和本地回退的保险，值得提前。

复现命令：`python tools/poc/poc4_stream_probe.py`（本地 qwen3:8b）；DeepSeek 首 token/完整延迟见 POC-6 脚本。

---

## POC-5：零成本红线表（G1–G15 选型边界）

> 红线：除既有 DeepSeek token 费外，不新增云 API/托管服务/SaaS 许可/硬件采购。连接器只用客户既有飞书/钉钉/Confluence/Notion/SharePoint 账号（其既有订阅），我方不承担 SaaS 费用。

| 编号 | 能力 | 采用组件（零成本） | 本地/付费/硬件 | 必须替换掉的原方案 | 结论 |
|---|---|---|---|---|---|
| G1 | 混合检索 | Milvus 3.0.6 BM25 + 中文 analyzer + RRF | 本地；无应用费；CPU/内存 | 云向量检索/托管 ES | 可用；需新 collection 回填 |
| G2 | Rerank | `bge-reranker-base`/`v2-m3` CPU（ModelScope） | 本地；无费；CPU≈10 核 + RSS 1.5–3GB | 云 rerank API（Cohere/Azure 等） | 默认 base；v2-m3 可选 |
| G3 | Query 改写 | Ollama qwen3:8b 或现有 DeepSeek | 本地 GPU / 既有 token 费 | 新云 LLM Key | 可用；think=false/短提示 |
| G4 | 检索评测集 | 本地表 + runner（MySQL） | 本地；无费 | 云评测平台 | 可用 |
| G5 | 文档/分段 ACL | `acl_entry` + 本地 PermissionService | 本地；无费 | 商业权限 SaaS | 可用；需改读路径 |
| G6 | 组织/部门 | 本地 MySQL 表 + 管理页 | 本地；无费 | 云 IAM | 可用 |
| G7 | SSO | Spring Security OIDC/SAML2/LDAP | 本地组件；客户自有 IdP（其既有许可） | 我方采购付费 IdP（不） | 可用；按客户协议 |
| G8 | 流式/引用/反馈 | Spring MVC `SseEmitter` + fetch/ReadableStream | 本地；零新依赖（reactor 已在） | 商业聊天 SDK | 可用；S |
| G9 | 连接器/增量同步 | 飞书/钉钉/Confluence/Notion/SharePoint 官方 API（客户账号）+ 本地调度 | 本地代码；客户既有 SaaS 订阅；无新增 API 费 | 商业连接器平台/托管同步 | 可用；注意限流/权限 |
| G10 | OCR/表格 | PaddleOCR 3.8.0 CPU（ModelScope；PP-StructureV3 待测） | 本地；无费；CPU/RSS≈570MB | 云 OCR（阿里/腾讯/百度） | 默认 CPU；VLM 仅顺序增强 |
| G11 | 检索质量可观测 | `qa_trace`/`usage_daily` + Micrometer | 本地；无费 | APM SaaS | 可用；补 token 用量 |
| G12 | 审计扩展 | `audit_log` 扩展 + 审计查询 | 本地；无费 | 商业审计 SaaS | 可用 |
| G13 | 异步任务队列 | `document_task` + Redis Stream / DB outbox | 本地 Redis；无费 | RabbitMQ 商业版/云队列 | 可用；不引 Kafka |
| G14 | 权限一致性 | 复用 `KbVisibilityPolicy`/PermissionService | 本地；无费 | — | 可用 |
| G15 | 开放 API/API Key/Webhook | 本地表 + 过滤器 + 签名/重试 | 本地；无费 | API 网关 SaaS | 可选；P1.3 |

**特别记录（不纳入 POC 实测）**：
- **DeepSeek OCR API**（`/api/ocr/`，按文件/页计费，返回逐页文本）：可用，但**违反零成本红线，默认不启用，需用户单独批准**；本地替代 = PaddleOCR（默认）/ qwen2.5vl:7b（GPU 空闲时顺序增强）。本次未调用。
- **备选 OCR 第三条路：`deepseek-flash` 原生 Vision**（`input_modalities: ["text","image"]`）：可直接把页面图喂给 flash 识别，按 token 计费（不走 `/api/ocr/` 按页计费）。**备选，默认不启用，需用户单独拍板**（超出“只有问答 token 费”红线）。不实际调用的成本估算：一页 A4 约 1–2k 输入 token + 约 800–1500 输出 token，按 flash 现行价约 **$0.0006–0.0015/页 ≈ ¥0.004–0.011/页**（峰时约 2×）；未实测，需真实样张验证质量。**PaddleOCR 仍是默认主线（用户已拍板）**，本条仅备选。
- **DeepSeek 无 rerank/embedding 端点**；云 rerank 只能 LLM-as-reranker，已被用户收敛掉。
- **禁止清单**：云 rerank、云 OCR、云向量库、托管 OpenSearch/ES、商业连接器平台、新硬件、新 LLM Key、商业模型许可。

---

## POC-6：DeepSeek 端到端问答延迟拆解（真实链路）

### 6.1 结论

- 真实链路（Ollama `qwen3-embedding:0.6b` 查询 embedding + Milvus 向量检索 top5 + 构造 RAG prompt + DeepSeek `deepseek-chat` 流式生成）5 次实测：
  - **检索段**：embedding 29.3–49.4ms（中位 35.2ms）；Milvus 检索 4.38–5.97ms（中位 4.74ms）。
  - **DeepSeek 生成**：首 token **224.1–429.1ms**（中位 359.1ms）；完整回答 **469.3–799.6ms**（中位 555.0ms）；completion 48–74 tokens。
  - **叠加模拟 rerank（base P95 718.6ms）**：总首 token **996.4–1186.1ms**；总完整 **1241.6–1556.6ms**（最大 ~1.56s）。
  - **TOKEN/成本**：prompt 647–1009 tokens（5 chunks，实测 198–345 字/段、均值 264）；completion 48–74；total 695–1034；5 次 cache hit 512–768（命中率 67.8%–79.7%）、cache miss 135–243；按 flash 分档价（hit $0.003/$0.006、miss $0.15/$0.30、output $0.6/$1.2）：单次 **谷时 $0.0000506–$0.0000829 / ¥0.00036–¥0.00060**、**峰值 $0.0001012–$0.0001657 / ¥0.00073–¥0.00119**；每千次约 ¥0.36–1.19。原脚本按全量 cache-miss 计价属保守高估 ~2.5×，已按 hit/miss 分档重算。
  - **NFR P95≤5s**：成立且余量很大（最慢 1.56s 含重排）；即使 prompt 增大 3–5 倍仍有较大余量，需真实 chunk 长度复测。
  - **流式必要性**：在 DeepSeek 链路下完整回答 <1s，**流式不是满足 5s NFR 的硬性必需**；它的价值在首字体验（首 token 0.2–0.4s 即开始出字）、长答案、以及本地 qwen3:8b 回退（本地 thinking 开启时首答案 14.3s）。用户已优先流式，且成本 S，建议 P1.1 做。
- 模型与价格口径（2026-12-17 官方 models / pricing）：
  - `deepseek-chat` 是 legacy 别名；由 `GET https://api.deepseek.com/models` 的账号模型列表（只有 `deepseek-flash` / `deepseek-v4-pro`）与 legacy 别名配置推断，当前由 **DeepSeek-V4.1-Flash** 提供服务（POC-6 脚本未记录响应顶层 `model`，下次运行会补记）；单价对（cache-miss $0.15/$0.30、output $0.6/$1.2、cache-hit $0.003/$0.006 为 flash 现行价），但原脚本未按 hit/miss 分档，成本已按 hit/miss 重算为 **¥0.00036–¥0.00060/次（谷时）**。
  - flash 现行价（per 1M tokens，谷/峰）：cache hit $0.003/$0.006、cache miss $0.15/$0.30、output $0.6/$1.2；`deepseek-v4-pro` 更贵（cache hit $0.022/$0.044、miss $0.66/$1.32、output $1.98/$3.96）。
  - 峰时定义：周一至周五 UTC 01:00–04:00 与 06:00–10:00（不含中国法定节假日），其余含周末全天为谷时。本次实测约 15:1x CST = 07:1x UTC（周四），落在峰时，**实际账单按峰值**。
  - **配置改动红线**：当前 `application.yml:29` 的 `model: deepseek-chat` 实测走 **non-thinking**（首 token 224–429ms、output 48–74 tokens），不要改；现行 `deepseek-flash` / `deepseek-v4-pro` **默认 thinking**，若将来把配置改成 `deepseek-flash` 而不显式关闭 thinking，延迟与 token 会翻几倍。本任务未改配置。
- prompt 使用 5 段（实测 198–345 字/段、均值 264），实际生产快照更长时 token/成本线性上升（仍远低于预算）；本次 5 次 cache hit 512–768 / miss 135–243（命中率 67.8%–79.7%），说明前缀稳定、提示缓存生效；但 5 问共用同一长 system prompt，不代表真实负载也有 7 成命中。
- 零成本：仅使用既有 DeepSeek token（单次约 0.04–0.12 分）；无新增费用。
- **对 P1 的影响**：G11 `qa_trace`/`usage_daily` 需记录 prompt/completion/cache tokens 与成本（`ChatResponseMetadata.getUsage()` 可取）；DeepSeek 默认链路无需为延迟改造检索；流式按 S 优先级上移。

### 6.2 实测明细（5 次真实问答）

| # | 问题 | embed ms | Milvus ms | DS 首 token ms | DS 完整 ms | prompt / completion tokens | 谷时成本 ¥ | 峰值成本 ¥ | 总首 token（含 rerank 718.6ms） | 总完整（含 rerank） | 总完整（无 rerank） |
|---|---|---|---|---|---|---|---|---|---|---|---|
| 1 | 安装知识库系统的步骤是什么？ | 29.3 | 5.97 | 359.1 | 581.5 | 964 / 70 | 0.00053 | 0.00106 | 1112.9ms | 1335.3ms | 616.7ms |
| 2 | 报销审批需要哪些材料和审批流程？ | 35.2 | 5.08 | 366.0 | 555.0 | 755 / 54 | 0.00051 | 0.00101 | 1124.9ms | 1313.9ms | 595.3ms |
| 3 | 项目风险管理有哪些要求？ | 33.9 | 4.57 | 429.1 | 799.6 | 647 / 48 | 0.00036 | 0.00073 | 1186.1ms | 1556.6ms | 838.0ms |
| 4 | 员工请假流程怎么走？ | 44.0 | 4.74 | 312.0 | 549.5 | 678 / 52 | 0.00041 | 0.00083 | 1079.4ms | 1316.9ms | 598.3ms |
| 5 | 运维日常检查包括哪些内容？ | 49.4 | 4.38 | 224.1 | 469.3 | 1009 / 74 | 0.00060 | 0.00119 | 996.4ms | 1241.6ms | 523.0ms |

| # | total_tokens | cache hit / miss | 谷时成本 USD / CNY | 峰值成本 USD / CNY |
|---|---|---|---|---|
| 1 | 1034 | 768 / 196 | $0.0000737 / ¥0.00053 | $0.0001474 / ¥0.00106 |
| 2 | 809 | 512 / 243 | $0.0000704 / ¥0.00051 | $0.0001408 / ¥0.00101 |
| 3 | 695 | 512 / 135 | $0.0000506 / ¥0.00036 | $0.0001012 / ¥0.00073 |
| 4 | 730 | 512 / 166 | $0.0000576 / ¥0.00041 | $0.0001153 / ¥0.00083 |
| 5 | 1083 | 768 / 241 | $0.0000829 / ¥0.00060 | $0.0001657 / ¥0.00119 |

- 指标统计（min / median / max）：
  - embedding：29.3 / 35.2 / 49.4ms
  - Milvus：4.38 / 4.74 / 5.97ms
  - DeepSeek 首 token：224.1 / 359.1 / 429.1ms
  - DeepSeek 完整：469.3 / 555.0 / 799.6ms
  - 总首 token（含 rerank）：996.4 / 1112.9 / 1186.1ms
  - 总完整（含 rerank）：1241.6 / 1316.9 / 1556.6ms
  - prompt tokens：647 / 755 / 1009；completion：48 / 54 / 74
- 索引准备（500 chunks 重嵌入）：9.62s；`poc_e2e_1797491978` 已 drop，生产 collection 未触碰。
- 成本公式：`cache_hit/1e6*0.003 + cache_miss/1e6*0.15 + completion/1e6*0.6`（谷时）；峰值约 2×（hit 0.006 / miss 0.30 / output 1.2）；美元→人民币按 7.2 估算。原脚本按全量 prompt 走 cache-miss 计价属保守高估 ~2.5×，本表已按 hit/miss 分档重算。
- 复现命令：
  ```bash
  # 需要环境变量 DEEPSEEK_API_KEY（脚本不打印 key）；使用临时 collection 并自动 drop
  C:/Users/AslanLin/AppData/Local/Temp/p1poc/venv/Scripts/python.exe tools/poc/poc6_e2e_qa_probe.py
  ```

---

## 修订后的 P1 迭代建议（用户已把流式、OCR 提前）

| 迭代 | 包含 | 调整原因 | 预估 |
|---|---|---|---|
| **P1.1** | G1/G2/G3/G4/G11 + **G8 流式** + **新增建议（非原 G 编号）：问答 token 用量记录**（`ChatResponseMetadata.getUsage()`，含 cacheRead/Write） | G1 需新建 collection/回填（+1 子任务）；G2 默认 base CPU；G8 成本 S、Session 顾问链支持流式，可并行；全仓当前 `getUsage|promptTokens|totalTokens|completionTokens` 零命中，用户唯一成本项不可见，随流式一起做几乎零成本 | **8–9 周** |
| **P1.2** | G5/G6/G7/G12/G14 + **G10 OCR** + G13 队列 | OCR 上移；PaddleOCR CPU 不占 GPU（并发未实测）；G13 队列为 OCR/长任务必需 | **9–11 周** |
| **P1.3** | G9 连接器 + G15 API/Webhook（可选） | OCR 移出后周期缩短 | **7–9 周** |

合计 **24–29 周**，在 22–30 周内。关键前置：
1. P1.1 先做 1000 条旧向量“复制不重嵌入”迁移 POC（目标把 2.7h 重嵌入窗口降到 ~15–30 分钟）。
2. P1.2 验证 PP-StructureV3 表格模型；PaddleOCR 需 `enable_mkldnn=False`，评估版本/降级能否恢复 mkldnn 加速。
3. P1.1 流式开发同步验证生产代理的 SSE 不缓冲与断开清理；**新增建议（非原 G 编号）**：问答 token 用量记录（`ChatResponseMetadata.getUsage()`，含 cacheRead/Write）随流式一起做，写 `qa_trace`/`usage_daily`。

## P1.1 前仍需补测

1. **G1/G2 质量无真实基线**：POC-1 只测延迟，未在 `docs/eval/golden-set-v1.json` 上测 BM25/混合 vs 纯向量 Recall@5；G2 base vs v2-m3 真实质量差也无数据（合成集已饱和）。
2. **G3 Query 改写零实测**：延迟、Recall 收益、失败回退均未测。
3. **SSE 只有裸 HTTP 数据**：未过 `ChatClient.stream()`、未过 `SseEmitter`、未过 Vite 代理缓冲；未测客户端断连落库/取消、未测流式与 Session 压缩并发。
4. **OCR 端到端未测**：PDF→图渲染（DPI/无文本层判定）、10 页并发 2 的 RAM/耗时、PP-StructureV3 表格、公式、Java 侧 IPC/队列集成；合成 PNG 样本偏干净。
5. **POC-6 语料为合成且单轮**：500 chunks 由同一 fact 复制生成（实测 198–345 字、均 264 字）；真实 chunk 长度下 prompt token/成本/缓存命中未知；无冷启动首请求数字。
6. **规模未测**：50 万段下 index build 时间/内存、全文索引存储增量；迁移的“复用旧向量/双写/断点续跑/一致性校验/回滚演练”未演练。
7. **`text VARCHAR(2000)` 上限**：POC-1 schema 文本上限 2000（`poc1_milvus_bm25.py:75`），生产 >2000 字符长 chunk 是否截断/漏召未验证。

## 未完成/明确限制

1. **POC-2 GPU 路线未测（按收敛口径）**：仅给出显存/权重判断（问答走 DeepSeek 后 qwen3:8b 不常驻，6GB 理论上可容纳 embedding 0.6GB + v2-m3 FP16≈1.14GB），需要 GPU 延迟数字时需另装 CUDA torch/推理服务。
2. **POC-3 样本为合成 PNG，非真实扫描 PDF**；实际准确率/表格效果需客户样本复测；PP-StructureV3 表格结构化未测。
3. **POC-1 复用旧向量迁移未实测**；2.7h 是线性外推（5 万文档 × 10 段）。
4. **POC-2 20 题合成集两模型都饱和 1.0**；真实质量差需正式评测集（`docs/eval/golden-set-v1.json` 若可用，应复测 base vs v2-m3）。
5. **POC-6 5 次问答、prompt 647–1009 tokens**（5 段实测 198–345 字、均值 264）；真实库 chunk 更长时 token/成本/延迟会上升，需用真实 top5 复测；由 `/api/models` 列表 + legacy 别名推断为 `deepseek-flash`（POC 脚本未记录响应 model），价格按 flash 分档价（hit/miss/output）计算。
6. **POC-6 的 rerank 是模拟叠加**（用 POC-2 base P95 718.6ms），未在真实链路串联模型；P1.1 实现时需实测 base CPU 在真实并发下的端到端 P95。
7. **CPU 争抢（新增风险）**：PaddleOCR 16 线程与 rerank 12 线程（≈979% CPU）在 16 线程 CPU 上会互相抢核；POC-3 的 24.2–34.2s/页是单跑数字，生产并发会退化。建议 OCR 并发限 1、Paddle 限 8 线程并降优先级；rerank 限 1–2 并发、超时 800–1000ms 自动降级；P1.2 做一次并发压测。

## 环境清理

- 所有 `_poc_` Milvus collection 已删除（`list_collections` 无 `poc_*`）；生产 `kb_chunks` 未触碰。
- 临时 rerank 模型目录（`%TEMP%/p1poc/models` 与 `models_mem`）在测量后删除释放 C 盘；PaddleOCR 模型在 `~/.paddlex/official_models`；PaddleOCR 独立 venv 在 `%TEMP%/p1poc/paddle-venv`；POC venv 在 `%TEMP%/p1poc/venv`。
- Ollama 测试模型已卸载（`ollama ps` 为空），不影响 8088/5173 进程；两者全程 UP。
- `src/`、pom、package.json 均未改动；仅新增 `tools/poc/*.py` 与本报告。

---

## POC-7 DeepSeek 读图 OCR（2026-12-17，用户批准试跑）

**结论（一句话）**：**明显更好** —— 同一 5 张合成样张上，`deepseek-flash` 读图的文本准确率（1.0）、表格结构（Markdown 20/20 正确）与耗时（1.45–2.98s/页）全面优于 PaddleOCR 3.8 CPU（3/5 页 1.0、表格无结构、24.2–34.2s/页），单页成本约 ¥0.0014–¥0.0086（取决于提示词/缓存/峰谷）；**值得作为 OCR 候选方案（尤其表格/高质量场景），但它是付费 token、非零成本，需用户批准；PaddleOCR 仍是零成本默认主线。**

### 7.1 接口可行性

- `POST https://api.deepseek.com/chat/completions`（OpenAI 兼容，`messages[].content = [{"type":"image_url","image_url":{"url":"data:image/png;base64,..."}}, {"type":"text","text":"..."}]`）可用。
- **`deepseek-flash`**：5 页 × 2 种提示词全部 HTTP 200。
- **`deepseek-chat`（legacy 别名）**：**接受 image**，HTTP 200，耗时 1.37s，响应 `model=deepseek-flash`，page1 Prompt A 字符准确率 1.0；未出现 400/不支持。
  - usage：prompt 1019 / completion 181 / hit 0 / miss 1019 / total 1200；成本 谷时 $0.000261（¥0.00188）/ 峰值 $0.000523（¥0.00376）。
- 两种提示词：
  - **A（纯文本转写）**：`只输出图中文字，不要解释，保持原有阅读顺序。`
  - **B（表格保留结构）**：`请提取图片中的全部文字，按原有阅读顺序输出；如果包含表格，请用 Markdown 表格输出；不要添加任何解释或总结。`

### 7.2 PaddleOCR vs DeepSeek vision 逐页对比（主表：Prompt B 结构模式）

| 样张 | PaddleOCR 3.8 CPU 准确率/表格 | PaddleOCR 耗时 | DeepSeek vision B 准确率/表格 | DeepSeek B 耗时 | DeepSeek B tokens (prompt/completion/hit/miss) | DeepSeek B 单页成本 谷/峰（¥） |
|---|---|---|---|---|---|---|
| page1 中文 | 1.0 / 纯文本 | 29.71s | 1.0 / 纯文本正确 | 1.77s | 1064 / 396 / 896 / 168 | 0.00191 / 0.00382 |
| page2 中英混排 | 1.0 / 纯文本 | 30.22s | 1.0 / 纯文本正确 | 2.98s | 1064 / 444 / 896 / 168 | 0.00212 / 0.00424 |
| page3 表格 | 0.9474（token，**无 Markdown 结构**） | 25.62s | **Markdown 表格 20/20 单元格正确**（文本 token 0.72 含分隔符口径） | 2.10s | 1064 / 300 / 896 / 168 | 0.00150 / 0.00299 |
| page4 发票 | 1.0 / 纯文本 | 24.20s | 1.0 / 纯文本正确 | 1.45s | 1064 / 283 / 896 / 168 | 0.00142 / 0.00285 |
| page5 密集文本 | 0.9989 / 纯文本 | 34.23s | 1.0 / 纯文本正确 | 2.66s | 1064 / 811 / 896 / 168 | 0.00370 / 0.00741 |

> DeepSeek 侧字符准确率复用 POC-3 同一算法（去空白后 `SequenceMatcher`）；page3 B 的字符指标 0.72 因 Markdown `|`/`---` 额外字符，表格实际 20/20 单元格全对。

### 7.3 Prompt A（纯文本转写）逐页数据

| 样张 | 字符/表格 token 准确率 | 耗时 | tokens (prompt/completion/hit/miss) | 单页成本 谷/峰（¥） |
|---|---|---|---|---|
| page1 中文 | 1.0 | 2.04s | 1045 / 503 / 0 / 1045 | 0.00330 / 0.00660 |
| page2 中英混排 | 1.0 | 2.15s | 1045 / 542 / 0 / 1045 | 0.00347 / 0.00694 |
| page3 表格 | 0.9474（token；无 Markdown 结构） | 2.23s | 1045 / 560 / 0 / 1045 | 0.00355 / 0.00710 |
| page4 发票 | 1.0 | 1.57s | 1045 / 275 / 0 / 1045 | 0.00232 / 0.00463 |
| page5 密集文本 | 1.0 | 2.60s | 1045 / 729 / 0 / 1045 | 0.00428 / 0.00856 |

- Prompt A 只做纯转写时表格不还原结构（与 PaddleOCR 相同）；Prompt B 才能还原 Markdown 表格。
- 计价：`deepseek-flash` per 1M tokens 谷/峰：input hit $0.003/$0.006、input miss $0.15/$0.30、output $0.6/$1.2；USD→CNY 按 7.2 估算。峰时 = UTC 周一至周五 01:00–04:00 与 06:00–10:00；本次实测约 15:xx CST = 07:xx UTC（周四）属峰时，实际账单按峰值。
- 观察：Prompt A 5 次 cache_hit=0；Prompt B 5 次 cache_hit 均 896（workspace 提示/图片前缀命中），因此 B 成本显著低于 A；真实负载命中率取决于页/提示复用情况，不能按 896 直接外推。

### 7.4 对 P1 选型的影响

- **能力对比**：DeepSeek vision 在准确率（文本页全部 1.0 vs Paddle 3/5 1.0 + 密集页 0.9989）、表格结构（Markdown 20/20 vs Paddle 默认不还原）、耗时（1.45–2.98s vs 24.2–34.2s/页）上均**明显更好**；且不占本机 GPU/内存（云 API）。
- **成本约束**：单页 ¥0.0014–¥0.0086（Prompt B/A，谷/峰）；属于用户“除问答 token 外不新增费用”红线之外，**默认不启用，需用户单独批准**；PaddleOCR 仍是默认零成本主线（P1.2），DeepSeek vision 作为可选高质量/表格增强候选。
- **风险/限制**：合成样张非真实扫描件；5 页样本量小；依赖外网 API、数据出本机（合规需确认）、图片上传延迟/限流、价格变动；未测批量并发/配额/失败重试；Prompt A 表格无结构、Prompt B 文本页可能加 Markdown 标记。
- 复现命令（`DEEPSEEK_API_KEY` 仅从 env 读取，未打印/未落盘；输出 `%TEMP%/p1poc/ocr_samples/deepseek_outputs.json`）：
  ```bash
  python tools/poc/poc7_deepseek_ocr.py
  ```

### 7.5 thinking 开关与成本敏感性

**事实**：`deepseek-flash` 默认开启 thinking。POC-7 原始 usage 的 `completion_tokens_details.reasoning_tokens` 全非零，**reasoning 占 completion 的 40%–99%**：
- Prompt A：page1 321/503、page2 392/542、page3 499/560、page4 200/275、page5 522/729。
- Prompt B：page1 214/396、page2 294/444、page3 204/300、page4 208/283、page5 604/811（74%）。

**关 thinking 实测**（`thinking: {"type": "disabled"}` 被接受，HTTP 200；页面 Prompt B、5 页；`reasoning_tokens=null`）：

| 样张 | 默认 B 耗时 | 关 thinking 耗时 | 默认 B completion / reasoning | 关 thinking completion | 关 thinking 单页成本 谷/峰（¥） | 默认 B 成本 谷/峰（¥） |
|---|---|---|---|---|---|---|
| page1 中文 | 1.77s | 1.14s | 396 / 214 | 181 | 0.00095 / 0.00191 | 0.00191 / 0.00382 |
| page2 中英混排 | 2.98s | 1.07s | 444 / 294 | 149 | 0.00176 / 0.00353 | 0.00212 / 0.00424 |
| page3 表格 | 2.10s | 0.90s | 300 / 204 | 95 | 0.00153 / 0.00306 | 0.00150 / 0.00299 |
| page4 发票 | 1.45s | 0.86s | 283 / 208 | 74 | 0.00144 / 0.00288 | 0.00142 / 0.00285 |
| page5 密集 | 2.66s | 1.64s | 811 / 604 | 206 | 0.00201 / 0.00402 | 0.00370 / 0.00741 |

- 关 thinking 后 completion 降 ~2–4 倍（page3 300→95、page5 811→206），单页耗时降至 0.86–1.64s；成本区间变为 **¥0.00095–¥0.00402（谷）/ ¥0.00191–¥0.00804（峰）**（原默认 thinking 为 ¥0.00142–¥0.00741 谷）。
- page3 表格 Markdown、page1/2/4 文本仍正确（与默认 B 同等质量）。cache hit 仅 page1 命中 896（其余 0），命中率依赖前缀复用，不可外推。
- **成本结论修正**：DeepSeek vision OCR 单页约 **¥0.001–¥0.008**（关 thinking 后下界更低）；默认 thinking 时 reasoning 占 completion 40%–99%，**费用与延迟都被抬高**。若采纳为可选 OCR，调用应显式 `thinking: {"type": "disabled"}`；仍属付费 token，默认不启用。
- 复现命令：`python tools/poc/poc7_thinking_probe.py`（输出 `%TEMP%/p1poc/ocr_samples/deepseek_nothink_outputs.json`）。

---

## POC-8 PaddleOCR GPU 实测（2026-12-17，用户批准「实测一下」）

### 8.1 结论

- **GPU 值得启用（有 NVIDIA GPU 时）**：同一批 5 张样张，PaddleOCR 从 CPU 的 **24.20–34.23s/页** 降到 GPU 的 **0.26–0.76s/页**（热跑 0.33s），**加速约 41–93×**；模型初始化 4.01s → 1.48s。
- **准确率无退化**：5 页与 CPU 逐页完全一致——page1/2/4 `char_accuracy=1.0000`，page3 `table_token_accuracy=0.9474`（仍不输出 Markdown 表格），page5 `0.9989`（441/442 字）。
- **6GB 显存可与 embedding 共存**：先加载 `qwen3-embedding:0.6b`（约 1.24GB VRAM）再跑 GPU OCR，**峰值 3986 MiB / 6144 MiB（余 2009 MiB），无 OOM**，逐页耗时与单独跑基本一致（0.30–0.76s/页）。问答走远端 DeepSeek，本地不加载 `qwen3:8b`。
- 前提与限制：当前 GPU 环境依赖 NVIDIA 驱动/CUDA 12.6；无 GPU 时仍需 CPU 兜底（24.2–34.2s/页）。样张为 5 张合成 PNG，非真实扫描 PDF；表格结构还原、多页并发、embedding 并发请求未测（见 8.4）。

### 8.2 CPU vs GPU 逐页对比（同一批 5 张合成样张，同一 PP-OCRv6_medium 模型）

CPU 数据来自 `%TEMP%/p1poc/ocr_samples/paddle_outputs.json`（PaddleOCR 3.8.0，paddlepaddle 3.3.1 CPU，`enable_mkldnn=False`，CPU 基线 venv `%TEMP%/p1poc/paddle-venv` 未改动）；GPU 数据来自 `%TEMP%/p1poc/ocr_samples/paddle_gpu_alone.json` / `paddle_gpu_coexist.json`（paddlepaddle-gpu 3.3.1 / CUDA 12.6，`device='gpu:0'`）。

| 样张 | CPU 耗时 | GPU 耗时（单独） | 加速比 | CPU 准确率 | GPU 准确率 | GPU 峰值显存（单独） | GPU 峰值显存（+embedding 共存） |
|---|---:|---:|---:|---:|---:|---:|---:|
| page1 中文 | 29.71s | 0.72s | 41.3× | 1.0000 | 1.0000 | 2383 MiB | 3660 MiB |
| page2 中英混排 | 30.22s | 0.35s | 86.3× | 1.0000 | 1.0000 | 2685 MiB | 3986 MiB |
| page3 表格 | 25.62s | 0.30s | 85.4× | 0.9474（无 Markdown） | 0.9474（无 Markdown） | 2685 MiB | 3986 MiB |
| page4 发票 | 24.20s | 0.26s | 93.1× | 1.0000 | 1.0000 | 2685 MiB | 3986 MiB |
| page5 密集文本 | 34.23s | 0.42s | 81.5× | 0.9989 | 0.9989 | 2685 MiB | 3986 MiB |
| page1 热跑（第二遍） | 29.79s | 0.33s | 90.3× | — | — | 2685 MiB | 3986 MiB |

**显存与初始化补充**（`nvidia-smi` 每 100ms 轮询，取各阶段最大 used）：

| 指标 | CPU 基线 | GPU 单独 | GPU + embedding 共存 |
|---|---:|---:|---:|
| 起始已用显存（桌面等） | — | 955 MiB / 6144 MiB | 955 MiB（加载 embedding 后 2255 MiB） |
| 模型初始化耗时 | 4.01s | 1.48s | 1.53s |
| 初始化峰值显存 | — | 1211 MiB | 2512 MiB |
| 5 页 + 热跑期间峰值显存 | — | 2685 MiB / 6144 MiB（余 3310 MiB） | 3986 MiB / 6144 MiB（余 2009 MiB） |
| 进程 RSS（初始化后 → 结束） | 447.3 → 569.6 MB | 814.7 → 1413.4 MB | 1036.4 → 1675.6 MB |
| OOM | 不适用 | 无 | 无 |

- 共存细节：先用 Ollama `POST /api/embed` 加载 `qwen3-embedding:0.6b`（`ollama ps` 显示 `size_vram=1,237,246,279`，显存 used 955→2255 MiB），再初始化 GPU PaddleOCR 并跑 5 页；跑完以 `keep_alive: 0` 卸载 embedding，`ollama ps` 回到空。共存期间逐页耗时 0.76 / 0.36 / 0.30 / 0.30 / 0.52s（热跑 0.34s），与单独跑差异在噪声范围。

### 8.3 装了什么、装在哪、怎么复现

- GPU venv（D 盘，不占 C 盘）：`D:\tmp\p1poc_gpu_venv`（Python 3.12.10）；pip cache：`D:\tmp\pipcache`。
- 安装命令（实际执行）：
  ```powershell
  python -m venv D:\tmp\p1poc_gpu_venv
  D:\tmp\p1poc_gpu_venv\Scripts\python.exe -m pip install --cache-dir D:\tmp\pipcache --index-url https://www.paddlepaddle.org.cn/packages/stable/cu126/ paddlepaddle-gpu==3.3.1
  D:\tmp\p1poc_gpu_venv\Scripts\python.exe -m pip install --cache-dir D:\tmp\pipcache paddleocr==3.8.0
  ```
  - pypi 的 `paddlepaddle-gpu` 最新只有 2.6.2，与 paddleocr 3.8.0 不匹配；实际用官方 cu126 index 安装到 **3.3.1**，自动带入 CUDA 12.6 运行时库（cublas/cudnn 9.5.1.17/cufft/curand/cusolver/cusparse 等）。
  - 验证：`import paddle; print(paddle.__version__, paddle.device.is_compiled_with_cuda(), paddle.device.cuda.device_count(), paddle.version.cuda())` → `3.3.1 True 1 12.6`，`paddle.device.get_device()=='gpu:0'`。
  - 模型复用 `~/.paddlex/official_models` 中已有缓存（PP-OCRv6_medium_det / _rec），未访问 GitHub/HuggingFace。
- 复现命令（脚本头部有同样说明）：
  ```powershell
  $env:PYTHONIOENCODING='utf-8'
  D:\tmp\p1poc_gpu_venv\Scripts\python.exe tools\poc\poc8_paddle_gpu.py --mode all
  # 也可单独跑：--mode alone / --mode coexist
  ```
  - 输出文件：`%TEMP%/p1poc/ocr_samples/paddle_gpu_outputs.json`（合并）、`paddle_gpu_alone.json`、`paddle_gpu_coexist.json`（脚本也会打印 JSON）。
  - 未改动 `src/`、`pom.xml`、`package.json`；未动 8088/5173 用户实例；未动 CPU 基线 venv `%TEMP%/p1poc/paddle-venv`。

### 8.4 遗留风险

- **cuDNN 版本告警**：运行时报 `The installed Paddle is compiled with CUDNN 9.9, but CUDNN version in your machine is 9.5 ... may cause serious incompatible bug`。本次 5 页实跑正常，但生产启用前需对齐 CUDA/cuDNN（或改用官方匹配的运行时镜像），属于部署风险而非功能缺陷。
- **样本范围**：仅 5 张合成 PNG（非真实扫描 PDF），未测多页 PDF、低质量/倾斜扫描件；page3 表格仍不还原 Markdown 结构（与 CPU 一致，若需表格结构需另选 PP-StructureV3 等方案）。
- **并发未测**：共存测试仅验证「embedding 常驻 + 单请求顺序跑 OCR」的显存与耗时，未做 embedding 并发请求、OCR 多 worker 并发、长时间驻留下的显存泄漏观察。
- **环境依赖**：GPU 启用需要 NVIDIA 驱动与 CUDA 运行时；无 GPU 环境必须回退 CPU（24.2–34.2s/页）。venv/pip cache 留在 D 盘（共约 GB 级）未清理，CPU 基线 venv 仍在 `%TEMP%`（C 盘 6.8GB 余量）——如长期不用可删，但报告保留路径以便复查。
