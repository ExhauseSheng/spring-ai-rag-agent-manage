# P1.2-S41 显卡自动开关化（阶段 1 落地记录）

> 日期：2026-12-22 ｜ 机器：RTX 3060 Laptop 6144 MiB ｜ 分支 `feature/p1.2` ｜ **未 commit / 未 push**

## 0. 结论（先说清楚边界）

- **「默认开」= 探测与显存准入默认开**；在线问答链路**仍默认无 rerank**（`app.retrieval.rerank.enabled=false`）。
- 6144 MiB 卡实测：空闲可用 4858 MiB；embedding 3108 + GPU rerank 3108 = 6216 → **在线问答与 GPU rerank 不能共存**。
  GPU rerank 仅适用于离线评测/批处理窗口（或 ≥8 GB 卡，届时须重测）。
- 在线路径的「回退」= **退回无 rerank 原序**，复用既有熔断（3 次 / 60 s）；不做 sidecar 热切 CPU
  （CPU 32 候选 4635 ms > 2000 ms 阈值，切换后每次请求都要吃满超时）。
- CPU sidecar / 显存不足 / 探测未就绪 / sidecar 不可达 → **拒绝生效**，原序返回 + 限流 WARN + 配置页提示。

## 1. 组件与文件

| 位置 | 作用 |
|---|---|
| `gpu/GpuProperties` | `app.gpu.*` 绑定（默认值见 §6） |
| `gpu/GpuProbe` | 后台单线程探测：nvidia-smi（1000 ms）+ sidecar `/health`（800 ms），30 s 缓存，请求只读快照 |
| `gpu/GpuSnapshot` | 不可变快照；空闲显存取 sidecar 与宿主的 **min** |
| `gpu/GpuBudgetGuard` | 仲裁 API：`tryAcquire(purpose, requiredMib)` / `allows` / `release()` / `evictEmbedding()`；结构化限流 WARN |
| `gpu/EmbeddingEvictor` | Ollama `POST /api/embed` + `keep_alive=0`（默认禁用） |
| `retrieval/RerankService` | 在线第一个调用方：门禁 + 首次准入 + 每 20 次抽样，熔断后重新准入 |
| `knowledge/QaConfigService` | 生效 rerank 被显卡拒绝时，`effectiveRerankEnabled=false` + `retrievalWarning` |
| `tools/rerank/serve_rerank.py` | `/health` 新增 `free_mib`（`torch.cuda.mem_get_info()`）与 `model_loaded`；`cuda_available` 原已有 |

## 2. 真机发现：WDDM 下 sidecar 会高估空闲显存（已修）

装载 GPU rerank 后同机同一时刻（fp32）：

- `/health`（原始响应）：`{"status":"ok","model":"bge-reranker-base","threads":12,"device":"cuda","dtype":"fp32","cuda_available":true,"free_mib":4014}`
- `nvidia-smi --query-gpu=memory.free`：**2329 MiB**

fp16 侧车复测同样复现：`free_mib=4580` vs nvidia-smi **2950–2956**（2026-12-22 13:43 / 13:56 两次）。

若按 sidecar 自报判断，4014 > 3400 阈值会**误放行**。因此 `GpuSnapshot.freeMib()` 改为两者都有时取 **min**；
未知（两侧都拿不到）→ `free_mib_unknown` 拒绝。这条是阶段 0 方案之外、真机验出来的修正。

### 2.1 准入两段口径（P1 修复，2026-12-22 晚）

侧车**启动即把模型常驻**（`load()` → `_model.to(device)`），装载后 free 必然跌到 2329 一类水平。
若仍套用装载前阈值 3400，第二次请求起会 `insufficient_vram` **永久拒绝**（GPU rerank 只能跑一次）。
故 `/health` 增加 `model_loaded`，`denyReason()` 分两段：

| 状态 | 判定 | rerank 阈值 |
|---|---|---|
| `model_loaded=false` / **null（老侧车未知，保守）** | `free >= max(requiredMib, min-free-vram-mib)` → `insufficient_vram` | 3400 |
| `model_loaded=true` | `free >= post-load-min-free-vram-mib`，只防 OOM → `pressure_floor` | **800**（独立键） |

**算术口径（别再写反）**：装载后 free = min(4580, 2956) = **2956**；2956 < 3400，
若沿用装载前阈值会被永久拒绝 —— 这正是 P1；改两段式后按 800 下限判定 → 放行。
所以“放行”的原因不是“高于 3400”，而是“**装载后不再看 3400**”。

`min-free-vram-mib` **只用于装载前**；装载后改用独立键 `post-load-min-free-vram-mib`（默认 800，**该键生效**；
代码里不再保留同义常量 `MODEL_LOADED_FLOOR_MIB`，避免两个真值）。
结构化 WARN 增加 `modelLoaded=true|false|unknown`，两条分支日志可区分。

在线场景 embedding 常驻 3108、rerank 未装载 → free≈1750 < 3400 → 仍被第一段拒绝（符合「在线不上 GPU rerank」）；
离线批处理装载后持续可用。单测覆盖四种组合（未装载 4858 放行 / 未装载 1750 拒绝 / 装载后 2329 放行 / 装载后 700 → `pressure_floor`）。

真机复验（8090，连续请求）：

- **真实 GPU 侧车**（`model_loaded=true`，`free_mib=4580`、nvidia-smi 2939 → 取 min，走装载后地板 800）：
  2 次 recall-test 均 `candidates=20 rerankedCount=20`，侧车日志 `POST /rerank 200`，**零拒绝 WARN**；
  `qa_trace` 佐证 `rerank_applied=1`、暖态 `rerank_ms=84`（首轮 842 含 warmup）。
  → P1 正向验证：装载后可持续真跑，不是“只能第一次”。
- **桩 `model_loaded=false, free=1750`**：3/3 拒绝，`candidates=5 rerankedCount=0`，
  WARN `reason=insufficient_vram device=cuda freeMib=1750 threshold=3400 modelLoaded=false`，HTTP 全 200。

## 3. 探测与开销

- 启动：`ApplicationReadyEvent` 后异步调度，**不阻塞启动**、不占显存（nvidia-smi 不分配）。
- 请求路径：只读 volatile 快照（微秒级），**没有任何同步 HTTP / 进程调用**。
- 看门狗只在两处：① **首次必检**（准备启用/载入前，`gpuAdmitted=false` 初值保证；熔断后半开同样复位）；
  ② 之后每 **20** 次请求抽样。**不是「每 20 次才判一次」**：请求路径每次仍只读内存快照（微秒级）；
  抽样只决定是否补限流 WARN + `requestRefresh()`，真正的 nvidia-smi / `/health` 探测由 `GpuProbe`
  30 s 后台线程兜底（受 probe-cache-ms 去重，实际 ≤2 次/分钟）。探测成本不占请求线程，也不高频打扰驱动。
- `refreshAsync()` 受 `probe-cache-ms` 节流 + 单飞标志（`AtomicBoolean`）去重。

## 4. 在线验收（实际执行，2026-12-22 13:40–13:42）

环境：`java -jar ... --server.port=8090 --spring.profiles.active=local`，数据库指向副本
`spring_ai_rag_agent_manage_s41_base`（V13，645 片段），Redis db3；sidecar 用 8011 桩（`target/s41/stub_sidecar.py`，
仅验收用，未入库）。问题固定 1 条，`POST /api/knowledge-bases/{kbId}/recall-test`。

| 注入 | 结果 | 关键日志 |
|---|---|---|
| ① `min-free-vram-mib=7000`（桩 cuda/free=1000/**model_loaded=false**） | 3×HTTP 200，`candidates=5 rerankedCount=0`，**1 条 WARN** | `reason=insufficient_vram device=cuda freeMib=1000 threshold=7000 modelLoaded=false` |
| ② 停掉 sidecar | 3×HTTP 200，`rerankedCount=0`，**1 条 WARN** | `reason=sidecar_unreachable device=unknown freeMib=3586 threshold=7000 modelLoaded=unknown` |
| ③ sidecar `--device cpu` | 3×HTTP 200，`rerankedCount=0`，**1 条 WARN** | `reason=sidecar_device_cpu device=cpu freeMib=3583 threshold=7000 modelLoaded=false` |

限流验证：8 次请求只打 **1 条** WARN（同一原因 60 s 一次），字段齐全 `reason= / device= / freeMib= / threshold=`。

### 4.1 10 题流式对比（同题目、同会话策略）

题目固定为 `D01,D02,P03,T01,SYN-05,T02,T03,NA-01,NA-05,N06`（leader 基线同集）。每次测前清空副本库
`ai_session*`（副本允许），先 1 题 warmup 再按顺序 10 题；SSE 首 `delta` 记首字，`done` 记总耗时。

| 组 | 首字 P50/P95/max | 总耗时 P50/P95/max |
|---|---|---|
| 基线（leader，默认配置） | 502 / 559 / 559 | 522 / 679 / 679 |
| GPU 开·Run2 | 314 / **693** / 693 | 474 / 757 / 757 |
| GPU 开·Run3 | 408 / **570** / 570 | 461 / **922** / 922 |
| **GPU 关（对照，一键回滚）** | 331 / **585** / 585 | 518 / 719 / 719 |

> **Run1 无效，已从表中移除**：测前未清空 `ai_session*`，session 带着此前 11 轮历史（859ms warmup 后 D01 已 470ms），
> 违反「同题目、同会话策略」的可比条件，不作证据。

**P95 口径**：10 题样本下 P95 按 `round(0.95×(n−1))` 取到最后一个样本，**数值上等于 max**
（基线 max 559 = P95 559 即是证据）。所以“首字 P95 ≤659”实质是“**没有单题超过 659**”，不能当统计显著性用。

门槛「首字 P95 ≤659、总 P95 ≤779、单题 ≤+10%」：Run3 首字 PASS、GPU 关对照两项均 PASS；
Run2 首字 P95 **693** 由单题 `T03` 顶起（逐题：T03=693，其余 198–585）。
未全 PASS 的逐题定位如下，**最终定性以独立验证为准**：
- 超 +10% 的只有 `P03/T02/T03` 的**总耗时**（及 Run3 的 P03 首字 +14.7%）。这三题每轮**生成内容本身在变**：
  T03 三轮 12 字拒答 / 71 字作答 / 75 字作答，P03 41/93/104 字；GPU 关对照里 T03 也生成 155 字、
  总耗时 670ms（比基线 517ms 高 30%）。
- P50 全组均优于基线（314–408 vs 502）；有效轮次里 GPU 开 Run3 首字 P95 570、GPU 关对照 585，均 ≤659。
- rerank 关闭时 S41 在线路径只有 30s 一次后台探测，不碰请求线程；GPU 开/关分布重叠。
- `T02/T03/M01` 的「检索排不上 → 生成层拒答」差异按要求**单独列出、未顺手修**；本轮 T02/T03 有时被模型作答。

原始行数据：`target/s41/s41_10q_*.json`（本机，未入库）。

在线 P50（暖态，同一问题重复）：

- 默认产品配置（rerank 关闭）：42–138 ms，中位 ≈70 ms（VM 噪声大）；
- 拒绝路径（min-free=7000，30 s 缓存）：**42–47 ms**（8 次，首轮 523 ms 为 embedding 冷启）。
  → 拒绝分支只做内存判定，**无劣化**；先前用 `probe-cache-ms=1000` 压测时看到的 +30 ms 是探测频率人为调高所致。

回滚验证：`GPU_ENABLED=false` → 启动日志 `app.gpu.enabled=false：显卡探测与仲裁关闭（一键回滚语义）`，
`candidates=20 rerankedCount=20`（回到旧行为：深池 + 真调 sidecar），HTTP 200。

## 5. 离线验收（实际执行，2026-12-22 13:43）

GPU rerank 的 `P95` 指标**仅属于离线评测/批处理路径**，不进在线承诺。本次用
`serve_rerank.py --device cuda --dtype fp16`（embedding 仍常驻，nvidia-smi free=2950）直接 POST `/rerank`，
20 文档 × 500 字：warm 2 次后 5 次 **43.1 / 44.3 / 64.3 / 45.2 / 43.1 ms**（P50 ≈ 44 ms、P95 ≈ 64 ms、
首轮 564 ms 为模型/内核加载）→ **满足「P95 不劣于 32/67 ms」**。该时延是在 embedding 常驻、仅剩
2.9 GB 的紧张条件下取得的，属离线批处理的保守值。

在线链路本次**未启用 GPU rerank**（显存不允许），因此**不宣称任何在线 GPU rerank 时延**。
离线全量 99 题评测仍应在获批窗口单独跑（本轮只做单请求基准）。

## 6. 配置与回滚

新增（全部在 `app.gpu.*`）：

| 键 | 默认 |
|---|---|
| `enabled` | `${GPU_ENABLED:true}` |
| `host-probe-timeout-ms` | 1000 |
| `health-timeout-ms` | 800 |
| `probe-cache-ms` | 30000 |
| `min-free-vram-mib` | 3400（**仅装载前**口径） |
| `post-load-min-free-vram-mib` | 800（**装载后**安全下限） |
| `require-sidecar-device` | cuda |
| `evict-embedding-on-pressure` | false |
| `embedding-rewarm-ms` | **5000**（实测重预热 3.51–3.99s，取 4s+25% 余量） |
| `watchdog-sample-every` | 20（**首次必检 + 之后每 20 次抽样**，由 `gpuAdmitted=false` 初值保证；请求路径每次仍读内存快照，抽样只决定是否补限流 WARN + `requestRefresh()`，真探测由 `GpuProbe` 30s 后台线程兜底） |

现有四项**未改**：`rerank.enabled=false`、`timeout-ms=2000`、`max-candidates=32`、`max-rerank-candidates=32`
（`circuit-failure-threshold=3` / `circuit-open-ms=60000` 同样未改）。
附带修正：`RetrievalProperties.Rerank.endpoint` 的 Java 默认值 `localhost:8010` → `127.0.0.1:8010`。

回滚：`GPU_ENABLED=false` 一行 → 探测/仲裁/拒绝/告警全关，行为与 S41 之前逐字一致。

## 7. cuDNN 与 S47

- **本轮不装 cuDNN 9.9**：借用的 9.1 已跑出 32/67 ms；BERT cross-encoder 瓶颈在 GEMM；
  系统级安装会与 torch 自带 `nvidia-cudnn-cu12` 抢 DLL；Paddle GPU OCR 在 6 GB 卡本就不可用。
  未来安装路径：独立目录 + 启动脚本前置 `PATH`/`CUDNN_PATH`，venv 内精确钉版本，回滚删两行 + `pip uninstall`。
- 与 S47 正交：`app.gpu.*` 与 `app.llm.*` 零交叉；单测 `ChatModelGpuOrthogonalityTest` 断言翻转
  `GPU_ENABLED` 不改变 DeepSeek 选择，并反射守住 `answerChatModel` 签名不引入 gpu 类型。

## 8. 运维须知（S46 收口要写）

- **V7 旧库 + 新代码会 500**：`Unknown column 'retrieval_mode'`（V13 加的列）。线上库当前 V7，
  换 jar 前必须先跑 Flyway 到 V13；不允许“先换 jar 再迁库”。
- `T02/T03/M01` 的「检索排不上 → 生成层拒答」是既有基线行为（与 `docs/eval/v2-A.json` table 1/4 一致），
  S41 不修、也不作为回归失败；出现生成内容差异时按题目单列，不与 S41 混谈。

## 9. 测试与复现

- `mvn test`：**380 运行 / 0 失败 / 0 错误 / 0 跳过**（基线 344 + 新增 36）。
- 新增用例：`GpuBudgetGuardTest`(19，含直接打 `denyReason` 的两段准入 5 条)、`GpuProbeTest`(6)、
  `RerankServiceGpuGateTest`(9)、`QaConfigServiceTest` 新增 1、`ChatModelGpuOrthogonalityTest`(1)。
- 复现命令（本机，端口只允许 809x / 801x）：
  - 侧车：`"%TEMP%\p1poc-gpu\Scripts\python.exe" tools/rerank/serve_rerank.py --port 8010 --device cuda`，
    `curl http://127.0.0.1:8010/health`；
  - 失败注入：`python target/s41/stub_sidecar.py cuda 1000 8011 0`（**末位 0 = model_loaded=false**，
    否则 1000 ≥ 800 会被当成“已装载”放行，注入 ① 失效）+ 应用参数
    `--app.gpu.enabled=true --app.retrieval.rerank.enabled=true --app.retrieval.rerank.endpoint=http://127.0.0.1:8011 --app.gpu.min-free-vram-mib=7000`。
    ⚠️ **漏写末位 `0` 不会报错**：spring 会把它当"已装载"，`free=1000 ≥ 800` 直接放行，
    表现为「① 注入看起来通过了但根本没走到拒绝分支」。判定必须落在 WARN 原文上（要看到
    `reason=insufficient_vram` 和 `modelLoaded=false`），不能只看 HTTP 200 + `rerankedCount=0`。
  - ⚠️ **侧车地址只有一个配置键：`app.retrieval.rerank.endpoint`（默认 `http://127.0.0.1:8010`）。
    不存在 `app.gpu.sidecar-endpoint`** —— spring 会静默忽略未知前缀，写错键不会报错，只会让注入打不中。

## 9. 独立验证结论（`docs/s41-verify.md`）

测试工程师在独立 worktree、独立数据库副本、独立端口上重跑，结论 **PASS（P0=0 / P1=0）**。三条要点：

1. **P1 真机闭环**：真实侧车 `model_loaded=true / free=2644` → 连续 3 次走 `RerankService` 均
   `rerankedCount=11`（这是修好的唯一硬证据；直接 POST `/rerank` 不算）。
2. **在线无劣化的主证据是结构性的，不是计时**：抓线程栈证明 `gpu-probe` 的工作（nvidia-smi 调用、
   `/health` 请求）**从不出现在 `http-nio-*` 线程上**。计时数字见下一条，已降级为佐证。
3. ⚠️ **本文 §4 与 `s41-baseline.md` 的首字/总耗时数字是单次采样，不是阈值**：同题同脚本同默认配置复跑，
   `meta` P50 落 **567–691**，基线 559/679 **无法复现**，已排除侧车/冷启动/召回段/DeepSeek 首包。
   受 LLM 侧波动支配，**不要再拿 659/779 卡验收**。

## 9.1 已知缺口（不在 S41 范围内，登记给 S44）

- `recall-test` 接口的响应里**没有 `rerankedCount`**，验收只能从 `app-*.log` 里读。
  建议 S44 把 `rerankedCount` / `rerankApplied` / `retrievalMode` 一并加进 `RecallResult`，
  让"是否真重排"这件事**可直接判定**，不必靠日志。