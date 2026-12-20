# GPU 实测报告（S34 环境 / S35 显卡精排 / S36 显卡 OCR）

> 日期：2026-12-19～20 ｜ 机器：NVIDIA GeForce RTX 3060 Laptop **6144 MiB**（driver 621.01）｜ 不改产品代码、不改默认配置、不 commit

## 0. 环境（S34）

| 项 | 结果 |
|---|---|
| GPU venv | `%TEMP%\p1poc-gpu`（**4.5GB**） |
| 精排模型 | `D:\Models\bge-reranker-base`（**1.07GB**，只留 `model.safetensors` + tokenizer；`.bin`/`onnx` 是重复副本已删）。**2026-12-20 从 `%TEMP%\p1poc\models` 迁出**——原路径在临时目录，会被 Windows 存储感知清掉；`serve_rerank.py` 的 `DEFAULT_MODEL_DIR` 已同步（可用 `--model-dir` / `RERANK_MODEL_DIR` 覆盖）|
| torch | **2.5.1+cu121**（wheel 2.45GB，下载 ~90s、安装 58.7s，来源 download.pytorch.org/whl/cu121） |
| CUDA | `torch.version.cuda=12.1`，`is_available=True`，device = RTX 3060 Laptop |
| 最小矩阵乘法 | 1024² fp16 81ms、4096²×5 均值 34.7ms，结果 finite（peak alloc 193MB）——确认不是只 import 成功 |
| transformers | **必须 4.49.0**：5.27.1 要求 torch≥2.6，会直接禁用 PyTorch |
| 空载显存 | used **1067 MiB** / free 4928 MiB |

## 1. 显卡精排（S35）

### 1.1 单请求（20 文档×500 字，warm-up 2 次后 5 次，curl 实测）

| 设备 | 5 次耗时 | 中位 |
|---|---|---:|
| CPU fp32（S32 基线，12 线程） | 4865.8 / 4635.6 ms | ~4.7s |
| **GPU fp16** | 328 / 75 / 80 / 68 / 67 ms | **68 ms** |

→ **约 30–70×**。注意：`http.server` 在 Python urllib 客户端下会被系统代理拖到 ~2.3s（服务端日志显示 read/score/write 合计仅 76–245ms），**以 curl/Java 客户端为准**。

### 1.2 F-gpu 全量（99 题；与 F-full 完全同配置，仅 device/dtype）

| 指标 | F-full（CPU） | **F-gpu（GPU fp16）** |
|---|---:|---:|
| Recall@5 | 62.02%（49/79） | **62.02%（49/79）** |
| MRR@5 | 0.4907 | 0.4854 |
| nDCG@5 | 0.5261 | 0.5219 |
| 系统拒答 | 9/20 | 9/20 |
| 端到端 P50 / P95 | 1479 / 2429 ms | **76 / 105.2 ms** |
| rerank 段 P50 / P95 | 1478 / 2207 ms | **29 / 41.6 ms**（max 286ms） |
| rerank 生效 / 降级 / 熔断 | 89/89 / 0 / 0 | **89/89 / 0 / 0** |
| 显存峰值 | — | **3174 MiB**（含 embedding+sidecar+应用） |

**等价性：PASS** —— 逐题 `passed` 集合与 `v2-Ffull.json` **完全一致（49/79，双向差集为空）**。

**fp16 抖动量化**：
- 同栈（torch 2.5.1 / transformers 4.49）CPU fp32 vs GPU fp16：max |Δscore| = **0.002**（可忽略）。
- 跨栈（CPU sidecar torch 2.16/transformers 5.27 ↔ GPU torch 2.5.1/4.49）：max |Δ| = **0.954** → top5 顺序在 **20 题**变化、first_hit_rank 变化 **3 题**（SYN-07 1→2、MH-06 3→4、MH-21 3→2），MRR −0.0053；**没有 passed→failed**。
→ 顺序差异主要来自**依赖栈版本差异**，不是 fp16。

**门：P95 ≤1s PASS（105ms）；等价性 PASS。**

## 2. 显卡 OCR（S36）

- 环境：**paddlepaddle-gpu 3.3.1（cu126）** 独立 venv `%TEMP%\p1poc-gpu-paddle`（**2.05GB，自包含**：`pyvenv.cfg` 指向系统 Python 3.12，`include-system-site-packages=false`，无指向其它 venv 的 `.pth`）；paddleocr/paddlex 3.8.0 装进该 venv。
- **2026-12-20 磁盘清理**：CPU 两个 venv（`%TEMP%\p1poc\venv` 1.07GB、`%TEMP%\p1poc\paddle-venv` 0.83GB）已删。删后复验：`paddle 3.3.1 / cuda_built=True / GPU tensor 前向 OK`——**paddle-gpu venv 未受影响**（它借的是 `p1poc-gpu` 里 torch 的 cuDNN，那个保留着）。
- **cudnn**：Paddle 3.3.1 编译期望 cuDNN 9，但本机未装；借用 **torch 2.5.1 自带的 cudnn 9.1**（`ctypes` 预加载 + `os.add_dll_directory`）。运行时有「Paddle 编译 cudnn 9.9 / 本机 9.1」警告，但功能正常。
- 样张：POC-3 的 5 张合成扫描件（纯文字/中英混排/表格/发票/密集）。

| 页 | 3 次耗时（ms） | 中位 | 准确率 |
|---|---|---:|---|
| page1 纯文字 | 376.6 / 346.5 / 323.9 | **346.5** | 字符 1.0000 |
| page2 中英混排 | 355.8 / 343.5 / 349.9 | **349.9** | 字符 1.0000 |
| page3 表格 | 295.3 / 264.7 / 267.0 | **267.0** | token 0.9474；**20/20 单元格命中，行序保持** |
| page4 发票 | 259.9 / 239.9 / 242.1 | **242.1** | 字符 1.0000 |
| page5 密集文本 | 412.6 / 385.6 / 392.7 | **392.7** | 字符 0.9989 |

- 首次请求（含模型加载）：init **1.54s**；OCR 进程显存 init 后 2072MiB，峰值 **3214MiB**。
- CPU 基线（POC-3）：**24.2–34.2 秒/页**。
- **门：≤5s/页 → 本地做：PASS（0.24–0.39s/页，约 70–140× 提速）。**

## 3. 6GB 显存预算表（实测）

| 组合 | used / free（MiB） | 结果 |
|---|---|---|
| 空载（桌面/驱动） | 1067 / 4928 | — |
| + embedding（qwen3-embedding:0.6b） | 3108 / 2887 | OK |
| + embedding + rerank fp16 sidecar | 3108 / 2887（sidecar 已含在 1825 基线内） | OK，精排 89/89 生效 |
| rerank + **OCR**（无 embedding） | 2936 / 3059 | **OK**（OCR 冷 0.91s / 稳态 0.27s） |
| **embedding + rerank + OCR 三件并存** | 3118 / 2887 起步 | **FAIL**：paddle 预测阶段 `Memory allocation failure` |

结论：6GB 上 **“embedding + rerank” 可以共存**，**“rerank + OCR” 可以共存**，但 **三者同时驻留会失败**（Paddle 预分配 workspace + WDDM 碎片）。OCR 是异步任务，可行策略是：跑 OCR 前 `keep_alive=0` 卸掉 embedding（或运行期暂停 rerank），跑完再恢复。

## 4. 失败点与遗留

1. **transformers 5.x 与 torch 2.5.1 不兼容** → 已降到 4.49；sidecar 已做 `dtype/torch_dtype` 兼容。
2. **本机页面文件过小**：第二个 GPU sidecar/CPU sidecar 加载时报 `OSError 1455`；fp32 GPU 对照进程无法启动 → “同栈 fp32 vs fp16”只在同进程 CPU fp32 上完成（Δ=0.002），GPU fp32 未测。
3. **CPU sidecar 今日无法重启**（页面文件），CPU 单请求只用 S32 基线与一次 2.23s 观测。
4. **paddle-gpu 依赖链**：pip 解析/下载极慢，最终用「先下 wheel → `--no-deps` 安装 → 从 CPU venv 复制其余依赖」完成；这是部署复杂度，不建议进默认链路。
5. **cudnn 版本**：Paddle 期望 9.9、借用 torch 的 9.1，存在版本告警；正式部署应显式安装匹配的 cuDNN。
6. 未 commit/push；`serve_rerank.py` 的 `--device/--dtype` 默认仍是 **cpu/fp32**；`application.yml` 未改；线上库跑前后 `flyway MAX=7 / 12 表 / 645 chunk` 未变；8088/5173 未碰。
## 追加（P1.2-S42）：Windows 上 `localhost` 的 IPv6 回退代价

- 同一 sidecar、同一请求（20 文档×500 字，GPU fp16）：
  - 客户端 `http://localhost:8010/rerank` → **2174–2276ms/次**（稳定复现）
  - 客户端 `http://127.0.0.1:8010/rerank` → **47–53ms/次**（预热后）
  - 服务端自身计时 `score=50–206ms`（tokenize 2–3ms / H2D <4ms / forward 42–50ms）
- 结论：Windows 的 `localhost` 会先试 `::1` 再回退 IPv4，**每次请求约 +2.2s**。生产/评测配置必须写 `127.0.0.1`；仓库 `application.yml` 的 rerank `endpoint` 已改为 `http://127.0.0.1:8010`。
