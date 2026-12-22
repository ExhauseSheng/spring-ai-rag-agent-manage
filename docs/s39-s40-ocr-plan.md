# P1.2-S39/S40 OCR 接进真实上传流程 —— 阶段 0 方案（rev.2）

> 2026-12-22 ｜ 分支 `feature/p1.2` ｜ **方案阶段：零 src 改动、未跑 GPU**
> S41 状态：**待独立验证（测试工程师进行中）**；本文档不代表 S41 已收口。
> 前提（S41 实测）：GPU OCR 0.24–0.39s/页、CPU 24–34s/页（约 100×，不回退 CPU）；
> embedding(3108) + rerank(3108) + OCR 三者不能共存（`paddle memory allocation failure`）；
> embedding 驱逐后重暖实测 3.51–3.99s（`app.gpu.embedding-rewarm-ms=5000`）。

## 1. 触发点

- 图片扩展名（png/jpg/jpeg/tif/bmp/webp）→ 必 OCR。
- PDF 用 PDFBox 逐页抽文本层：`needPages = 每页字符数 < 50 的页`。
  - `needPages > 30% 总页数` → 整档 OCR；
  - 否则**只 OCR 这些页**，其余页保留文本层（混合文档）。
- 上传参数 `ocrMode=auto|force|off`（默认 auto）：force 用于文本层乱码；off 用于隐私/纯文本。
  实际决策（auto 命中哪条、force/off、页数）写入日志与 `ocr_engine`。
- 理由：只看“页均字符数”会漏判带页眉的扫描页；按页判 + 30% 比例更稳。

## 2. 异步编排

- `document.status` 不变（PARSING→SUCCESS/FAILED）；新增 `ocr_status`：
  **PENDING（排队/等显卡）→ RUNNING → SUCCESS | PARTIAL | FAILED**。
  - PARTIAL：≥1 页成功、部分页 3 次仍失败；成功页照常入库。
  - FAILED：0 页成功，或等显卡超时（见 §2.1）。
- 进度：`ocr_pages_done / ocr_pages_total`，每页完成即写；前端轮询百分比。
- 重试：页级 3 次（间隔 1s/4s）；文档级失败只允许手动“重新识别”1 次，不自动无限重试。
- 幂等键：
  - 上传去重 = **`kb_id + sha256(原始文件字节)`**；命中同库 PARSING/SUCCESS 文档直接返回已有 docId（409「该文件已存在」）。
  - 任务幂等 = **`doc_id`**（同一文档内容不可变）；提交条件
    `WHERE ocr_status IS NULL OR ocr_status IN ('FAILED','PARTIAL') OR ocr_engine IS NULL OR ocr_engine <> :current`；
    引擎升级走显式重识别入口，不自动回填。
  - 存量文档 hash 为空，去重只对新上传生效（V14 起）。
- 线程池：新增 `ocrExecutor`（单 worker、queue 32），不占现有 `parseExecutor`；单 worker 天然串行。

### 2.1 PENDING 必须有终态

- 排队/等显卡累计超过 **5 分钟** → `ocr_status=FAILED`、`ocr_fail_reason=显存资源超时（5 分钟）`，
  允许手动重试；**不允许无限挂 PENDING**（不可观测是最坏状态）。

## 3. GPU 独占（复用 `GpuBudgetGuard`，不另造）

### 3.1 purpose 维度（S39 前置修正，阻塞）

`model_loaded` 是 **rerank 侧车**自报的，与 OCR 无关；把装载后地板 800 套到 OCR 会直接 OOM
（rerank 驻留 + free 2329 ≥ 800 → 放行 → OCR 申请 3214 → `paddle memory allocation failure`）。

- 新增 `GpuPurpose { RERANK, OCR }`；`denyReason(snapshot, purpose, requiredMib)`：
  - `purpose == RERANK && snapshot.modelIsLoaded()` → 装载后地板（`post-load-min-free-vram-mib=800`）；
  - 其他（含 **OCR 永远**）→ 装载前语义 `max(requiredMib, minFreeVramMib)`。
- WARN 已带 `purpose=`（S41 已有）。
- 单测锁：`modelLoaded=true, free=2329, purpose=OCR → insufficient_vram`；
  同参数 `purpose=RERANK → 放行`。
- 注释写清：OCR 实际门槛按 §3.2 的 `requiredMib=3214` 计算，是 **3514**（`3214+300`，并被共用装载前阈值 3400 兜底），不是 2936/3400 两个数叠加。

### 3.2 requiredMib 的口径与来源（实测三元组，rev.3 澄清）

| 场景 | used | free | total | 来源 |
|---|---:|---:|---:|---|
| OCR 单独（POC-8 原始 JSON） | **2685** | **3310** | **6144** | `%TEMP%\p1poc\ocr_samples\paddle_gpu_alone.json`：`gpu_peak_used_mib=2685`，`gpu_end=2685/3310/6144` |
| OCR 进程峰值（S36 文内记录） | **3214** | 未记录 | 6144 | `docs/eval/gpu-bench.md §2`（init 后 2072 → 峰值 3214，进程侧 used） |
| rerank+OCR 共存（无 embedding） | **2936** | **3059** | 6144 | `docs/eval/gpu-bench.md §3`（used+free=5995，差额 ≈149 为驱动保留） |

- **澄清（rev.2 写错的地方）**：2936 与 3214 **不是同一组 used/free**。2936 那一行同时刻记录的 free 是
  **3059**（5995 对得上）；3214 是另一轮 S36 的 OCR 进程峰值 used，**未记录 free**。
  `6144−3214=2930≈2936` 只是跨轮次巧合（保留显存与采样时点不同），不能据此把 3214 当 free。
- **取大不取小**（WDDM 下 free 会虚高）：`requiredMib = max(2685, 3214, 2936 的 used 侧) = **3214**`。
- `+300 MiB` 为 WDDM/CUDA context/桌面波动的经验余量（非实测）：门槛 `3214+300 = **3514**`；
  有效门槛 `max(3514, 3400) = **3514**`。**rev.2 的「有效门槛仍是 3400」作废**——取 3214 后确实抬高到 3514；
  驱逐 embedding 后 free≈4858，常规路径仍放行，只在 3400–3514 的边界更保守（符合“取大不取小”）。

### 3.3 空闲优先 + 饥饿兜底（在线问答不默认让路）

- 维护「最后一条在线问答时间 + 在飞问答计数」。
- OCR 只在 **空闲 ≥15s 且无在飞问答** 时取租约、才 `evictEmbedding()`；有流量则 OCR 让路，
  每 5s 重试。
- **饥饿兜底**：连续让路 ≥10 分钟 → 强制取一次租约（否则白天有流量时 100 页文档永远做不完）。
- 5s 等待 + 503 **只用于强制租约那一次**；正常路径不把 503 当默认。
- 驱逐 → 重暖（3.5–4s）必须落在空闲窗口；租约取到后若在线请求到达：
  - 正常租约：当前页跑完即释放（≤0.4s），重暖 ≤5s，问答最多等 6s，不 503；
  - 强制租约：问答等待 ≤5s，超时 503「文档识别中，检索服务预计 X 秒后恢复，请稍后重试」，
    前端转圈 + 倒计时 + 自动重试一次。
- 分时租约：单次独占 ≤10s 或 ≤20 页即让出，空闲 30s 后再取下一段；文档进度保留。
- OCR 准入：`tryAcquire(OCR, 3214+300=3514)` 通过才开跑；若 rerank sidecar 已装载 → 拒绝并提示运维停 sidecar
  （不自动杀进程）；否则 PENDING「等待显卡资源」。

### 3.4 `release()` 语义定死

- `release()` 在 S39/S40 只做两件事：**清 `gpuAdmitted` + 清独占标记**；
  不释放显存（sidecar/Paddle 在外部进程），真正的显存释放是 `evictEmbedding()`。
- 租约重取由 **driver 定时 + 空闲判定**驱动，不依赖 `release()` 触发。

### 3.5 重暖与在线问答（产品答案）

- 重暖责任方：OCR worker（租约结束时发一次 warm embed，预算 5000ms），完成后清独占标记。
- 在线问答：空闲优先阶段不受影响；租约与重暖窗口内最多等待 6s（强制租约 5s + 503 兜底），
  不给用户“静默变慢”——前端显示「文档识别中，检索服务预计 X 秒后恢复」。
- 理由：embedding 冷启必然 3.5–4s，且 3108+3214 > 4858；让后台上传等、不让主问答默认失败，
  但持续流量下必须靠饥饿兜底保证 OCR 终有进展。

## 4. 入库衔接

- OCR 输出统一转 **GFM Markdown**；v1 表格实现 = PaddleOCR 文本框按行聚类重建
  （`paddle-gpu-3.3.1-tblcluster-v1`，page3 20/20、行序保持）。不接 DeepSeek vision；
  不安装 `paddlex[ocr]`。PP-Structure 仅列为批次二候选（装依赖后作为可切换引擎）。
  包装成现有 `ParsedDocument` → `SplitStrategyFactory` 同一套策略 → `VectorSyncService`，**不新建链路**。
- v1 表格判据保守：≥3 列 + 列数一致 + 列 x 中心跨行稳定（≤页宽 12%）；两栏目录/表单式页面
  一律 `table=false`。**v1 明确不支持 2 列表格**（名称/金额、参数/值等会按普通文本切分）——
  已知能力缺口，批次二与表单页区分一起解决（列 x 区间重叠/合并单元格/PP-Structure 候选）。
  Java 侧解析 Markdown 时必须处理 `\|` 转义，不能直接按 `|` 数分隔符。
- 表格保留：切分器加「表格块不切」保护（递归切分遇到 Markdown 表整体成段）；超长表按行切且
  **重复表头**；`source_ref="第N页·表格"`。20/20 单元格与行序原样进 chunk。
- 文本页保持原章节标题链；图片/扫描页 `source_ref="第N页"`。
- `ocrMode=off` + 无文本层（或图片）→ **拒绝上传**（400）：
  「未检测到可提取文本（扫描件/图片）；已关闭 OCR，请改用自动或强制识别」——不生成 0 chunk 空文档。

## 5. 可观测

- 日志：`docId kbId taskId page/total purpose engine device costMs retry freeMib reason`；
  每页 DEBUG、文档级 INFO、降级/失败 WARN（同 doc 同原因 60s 一条，沿用 S41 限流）。
- 状态字段：`ocr_status / ocr_pages_done / ocr_pages_total / ocr_engine / ocr_fail_reason`；
  文档详情/列表接口回 `ocrProgress`。
- PARTIAL 必须可见：列表与详情显示 **「部分成功 (9/12 页)」**，`ocr_fail_reason` 列失败页号；
  不能只显示“成功”。
- 文案：识别中「识别中 3/12 页」；排队「等待显卡资源（预计 20 秒）」；
  部分成功「9/12 页识别成功，失败页已记录（第 3、7 页）」；
  失败「识别失败：显存资源超时/页面损坏，可重试」；
  无卡「OCR 需要显卡，当前无可用显卡，任务已暂停（不会退回 CPU）」。

## 6. 数据迁移

- 新增 **V14**（不改 V1–V13）：`document` 加可空列
  `content_hash CHAR(64) NULL`、`ocr_status VARCHAR(16) NULL`、`ocr_pages_total INT NULL`、
  `ocr_pages_done INT NULL`、`ocr_engine VARCHAR(32) NULL`（`paddle-gpu-3.3.1-tblcluster-v1` 19 字符，16 会截断）、
  `ocr_fail_reason VARCHAR(500) NULL`；
  加普通索引 `idx_doc_kb_hash(kb_id, content_hash)`，**不加唯一键**
  （存量 NULL/历史重复会让迁移失败，去重放应用层）。
- `ocr_engine_version` 是**代码常量**（当前 `paddle-gpu-3.3.1-tblcluster-v1`），不查库/不查文件；
  换表格实现必须改版本串，否则旧文档不会被重识别。
- 只在副本/临时库验证；线上不执行 DDL；升级顺序仍是**先 Flyway 后换 jar**。

## 7. 红线

方案阶段零 src 改动；未跑 GPU；未碰线上库；未占 8088/5173；未 commit/push。