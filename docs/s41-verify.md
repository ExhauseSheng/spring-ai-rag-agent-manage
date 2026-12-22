# S41 阶段 1 独立验证报告（测试工程师）

> 只验不改产品代码。变异验证仅在 `wt-s41-base` 内做，已还原并重跑全量。
> 主仓 `D:\ai-project\spring-ai-rag-agent-manage` 全程**只读**（本次未写入，见 §8）。

## 0. 快照头

| 项 | 值 |
|---|---|
| worktree | `D:\ai-project\wt-s41-base`，HEAD `4392bcc8604f9429dbf0222e8115c7329a63864d`（detached） |
| 后端端口 | **8095**（未用 8088/5173/8089–8092/8094） |
| 侧车端口 | 真实 cuda fp16 **8013**；桩 **8015** |
| 库 | 副本 `spring_ai_rag_agent_manage_s41_base`（18 表 / 645 chunk / flyway 13） |
| Milvus | `kb_chunks_s41_base` + `kb_chunks_v2_s41_base`（各 645） |
| LLM | DeepSeek 官方 `deepseek-chat`（`app.llm.provider=deepseek` 默认） |
| **最终 jar** | `spring-ai-rag-agent-manage-admin-0.0.1-SNAPSHOT.jar` |
| **jar SHA256** | `1B370CD0851421894AB007A240F74955726AE9492A54F7D2368BC667C5641B08` |
| jar mtime | `14:30:29`（晚于最后一次源码改动 14:28:46） |
| `mvn test` | **380 / 0 / 0 / 0**，BUILD SUCCESS；最新 surefire `14:30:06` > 源码 `14:28:46` |

**重要前置（必须先说）**：主仓 `GpuBudgetGuard.java` 在 **13:59:29** 又被改过一次（删掉 `MODEL_LOADED_FLOOR_MIB` 常量、改注释），晚于主仓 jar 的 `13:56:18`。也就是说 dev 自测的 375 与正向证据跑的是**旧 class**。我把最终源码同步进 worktree 重打 jar（`1B370CD0…`）后**把下面所有运行时证据全部重跑了一遍**，报告里的数字都来自这个最终 jar。逐行 diff 显示两版仅差该常量与注释，`threshold()` 函数体字节码一致（`javap` 已核）。

## 结论

**PASS。P0 = 0，P1 = 0。** 四条必验全部通过；变异验证两处均转红、还原后全绿。
另报 1 条 P2（doc/流程）+ 2 条 P2（现象记录），见 §9。

---

## 1. 首字 P95 定性 —— **单次抖动，不是系统性劣化**

用 dev 的逐题原始行（`target/s41/s41_10q_*.json`）复算（P95 用 `sorted[8]`，与 dev 同口径）：

| 轮次 | 首字 P50 | P95 | max | 总耗时 P95 |
|---|---|---|---|---|
| default（dev） | 466 | 700 | 795 | 814 |
| gpu_on_b（Run2） | 324 | 585 | **693** | 651 |
| gpu_on_c（Run3） | 427 | 518 | 570 | 657 |
| gpu_off（对照） | 362 | 547 | 585 | 670 |

**693 出自 Run2 的 T03**（唯一超 659 的单题）。关键证据——T03 是「回答长度自己会变」的题：

| 轮次 | T03 首字 | 回答字数 |
|---|---|---|
| default | 407 | 12（拒答） |
| on_b | **693** | 71 |
| on_c | 518 | 75 |
| gpu_off | 327 | **155** |

同一题在 on_c=518、off=327；答案从 155 字缩到 71 字时首字反而变慢，长度与首字无单调关系 → 属 LLM 首包抖动，不是 S41 引入的开销。旁证：多数题首字**低于**基线（D02 198/277/229 vs 基线 492；T01 309/268 vs 700）。

**口径必须写清**：10 题样本下 P95 数值上等于 max（基线 max 559 = P95 559 即证据），"P95 ≤ 659"实质是"无单题超 659"，**不是统计显著性**；也不能因单题超标就判回归。

**判定：单次抖动（非系统性劣化）。** 但不签"证据充分"——10 题×3 轮不足以在统计上排除 <10% 的劣化，这一条我按"未证伪"而非"已证明"记账。

## 2. 架构层证明：探测不碰请求路径 —— **PASS**

手段：桩 `/health` 慢 3s（`device=cuda free=4858 model_loaded=false slow=3.0`），同时压请求，抓 `jcmd Thread.print`。

- 桩日志证明 `/health` 确实慢：`14:36:44 health-start` → `14:36:47 health-end`（3s）。
- dump 解析（`s41v_chk_dump4.py`）：**82 个线程块 / 12 个 `http-nio-*` / 1 个 `gpu-probe`**；含 GpuProbe/NvidiaSmi/GpuBudgetGuard/GpuSnapshot 帧的 `http-nio-*` 线程数 = **0**。
- `gpu-probe` #93 原始栈（原文）：
```
"gpu-probe" #93 [8940] daemon ... WAITING (parking)
  at ...CompletableFuture.get(CompletableFuture.java:2072)
  at jdk.internal.net.http.HttpClientImpl.send(HttpClientImpl.java:934)
  at com.example.ragagent.manage.admin.gpu.GpuProbe.fetchHealth(GpuProbe.java:159)
  at com.example.ragagent.manage.admin.gpu.GpuProbe.probeNow(GpuProbe.java:142)
  at com.example.ragagent.manage.admin.gpu.GpuProbe.refreshQuietly(GpuProbe.java:133)
```
- 探测正卡在 3s `/health` 期间，同期 8 次 `recall-test`：`wall=588,52,51,47,48,75,71,43 ms`（首个 588ms 含连接/预热，其后稳定 43–75ms，**未出现 3s 等待**）。
- 代码侧佐证：`GpuProbe.snapshot()` 只读 `volatile`；`refreshAsync()` 走单线程 `executor`（`Executors.newSingleThreadScheduledExecutor(r -> new Thread(r,"gpu-probe"))`）；`RerankService.gpuAllows()` 只调 `allows()`（读 `volatile` 快照，不探测）。

## 3. 失败注入 ①②③ —— 全 PASS，且 ① 的桩**确实**传了 `model_loaded=false`

均走 `RerankService` 真实路径（`recall-test`），3 次请求。

**① 显存不足 + 未装载**（桩 `cuda 1000 8015 0`；应用 `min-free-vram-mib=7000`）
- 桩启动行原文：`14:40:21 stub on :8015 device=cuda free=1000 loaded=False slow=0.0s`（`False` 即证明传了 `0`）
- WARN 原文（**一条**，节流生效）：
```
GPU 仲裁拒绝 purpose=rerank reason=insufficient_vram device=cuda freeMib=1000 threshold=7000 modelLoaded=false
```
- 3×HTTP 200，`candidates=5 rerankedCount=0 tailTruncated=0`，`hits[].rerankScore` 全 null。

**② 侧车不可达**（停桩 65s，越过探测缓存）
```
GPU 仲裁拒绝 purpose=rerank reason=sidecar_unreachable device=unknown freeMib=2687 threshold=3400 modelLoaded=unknown
```
3×200，`rerankedCount=0`，1 条 WARN。

**③ CPU 侧车**（桩 `cpu 0 8015 0`）
```
GPU 仲裁拒绝 purpose=rerank reason=sidecar_device_cpu device=cpu freeMib=2721 threshold=3400 modelLoaded=false
```
3×200，`rerankedCount=0`，1 条 WARN。

**额外对照（回答组长第 3 条的疑虑）**：把桩改成 `model_loaded=true, free=1000` → 3/3 **放行** `rerankedCount=11`。这是设计意图（装载后只防 OOM，地板 800），不是缺陷；但它说明 ① 的证据必须同时包含「桩传 0」这一环——本次已贴桩启动原文，① 成立。

## 4. 真实侧车正向（P1 是否真修好的唯一硬证据）—— **PASS**

真实侧车 `serve_rerank.py --port 8013 --device cuda --dtype fp16`：
- `/health` 原文：`{"status":"ok","device":"cuda","dtype":"fp16","model_loaded":true,"free_mib":4428}`；同期 `nvidia-smi` free=2644 → `freeMib=min(4428,2644)=2644`，`2644 > 800` 放行。
- 走 `RerankService`（**不是**直接 POST /rerank）：`topN=20` 连发 3 次：
```
召回测试 queryTopN=20 ... candidates=11 rerankedCount=11 tailTruncated=0 validHits=11
```
×3，`hits[].rerankScore` 11/11 非空（`7.49609375 / 7.34765625 / 5.921875`），`null` 计数 0。
- 注意 `candidates=11`（非 20）是 `threshold=0.5` 过滤后剩 11 条，不是缺陷。

**同时否证了"装载后只能成功一次"**：第 2、3 次请求仍 `rerankedCount=11`。

## 5. 在线默认路径零影响 + 回滚 + 与 S47 正交

**默认配置（`rerank.enabled=false`，`GPU_ENABLED` 默认 true）**
- 真流式问答 3 题：`seq = meta,delta×N,done`；`done` 帧带 `traceId`；`Text=…1838年3月12日出生于英国伦敦 [1]。`（未拦截、未变形）。
- 日志：`ERROR` 行 **0**、`paddle` **0**、`gpu-probe` 相关异常 **0**（`grep "\sERROR\s"` 计数 0；日志里出现的 `error` 字样仅是 DeepSeek 的 `"will not trigger an error"` 提示）。

**回滚 `GPU_ENABLED=false`**
- 原文：`app.gpu.enabled=false：显卡探测与仲裁关闭（一键回滚语义）`，且**不再打印** `显卡探测已启动`（探测线程未起）。
- `rerank.enabled=true + 真侧车` 时行为与开启 GPU 无差别：`candidates=20 rerankedCount=20`（`topN=5 threshold=0.3`）/ `candidates=11 rerankedCount=11`（`topN=20 threshold=0.5`）。

**与 S47 正交**
- 启动日志：`对话模型已装配：DeepSeek（默认，deepseek-chat）` —— 在 `GPU_ENABLED=false` 与默认两种启动里都出现。
- `ChatModelGpuOrthogonalityTest`：`Tests run: 1, Failures: 0`（同一次全量里）。
- 反射断言守住 `answerChatModel` 签名不含 `app.gpu.*` 类型（读源码确认）。

## 6. 变异验证（测试有牙）—— 两处都转红，还原后全绿

> 仅改 `wt-s41-base`。每次改坏后 `(Get-Item $f).LastWriteTime = Get-Date` 强制重编译。

**M1：`threshold()` 装载后分支** `props.getPostLoadMinFreeVramMib()` → `Math.max(requiredMib, props.getMinFreeVramMib())`
```
[ERROR] Tests run: 19, Failures: 3, Errors: 0, Skipped: 0 -- in ...GpuBudgetGuardTest
denyReasonAllowsLoadedAbovePostLoadFloor: expected: null but was: "pressure_floor"
loadedModelUsesSafetyFloorNotPreloadThreshold: Expecting value to be true but was false
loadedModelBelowSafetyFloorIsRejectedAsPressureFloor: "…threshold=3400…" to contain: "threshold=800"
```
还原（SHA256 回到 `0EFDC572…`）→ 绿。

**M2：删掉 `RerankService.gpuAllows()` 里的 `gpuGuard.warnDenied(...)`**
```
[ERROR] Tests run: 9, Failures: 2 -- in ...RerankServiceGpuGateTest
deviceRefusalWarnsEvenWhenCallerSkipsRerank: Expected size: 1 but was: 0 in: []
refusalWarnIsThrottledToOncePerMinute:      Expected size: 1 but was: 0 in: []
```
还原（SHA256 回到 `F5880F6A…`）→ 全量 `Tests run: 380, Failures: 0, Errors: 0, Skipped: 0`，BUILD SUCCESS。

## 7. 单测数字

| 口径 | 数量 |
|---|---|
| 基线（4392bcc） | 344 |
| 现在 | **380**（dev 文档已同步为 380 = 344 + 36） |
| 新增构成 | GpuBudgetGuardTest 19 + GpuProbeTest 6 + RerankServiceGpuGateTest 9 + ChatModelGpuOrthogonalityTest 1 = 35，+ QaConfigServiceTest 新增 1 = 36 |

`-DargLine='-Xms128m -Xmx640m -XX:MaxMetaspaceSize=320m'`。

## 8. 主仓未被写入（证据）

- 主仓 22 个快照文件逐个 SHA256 复核：**内容 0 处不一致**；worktree 与主仓共有 327 个文件，**按 LF 归一后 0 处内容差异**（225 处仅 CRLF/LF 差异）。
- 唯一"变化"是主仓 `GpuBudgetGuard.java`（13:59:29，`5CD4185F…`）——**不是我改的**：我 13:58:46 的快照记录的是 `0EFDC572…`，方向是主仓→worktree（我把它同步进来重打包），从未反向写。
- 主仓 `target/` 无 14:00 之后新增文件；`target/s41-storage` 为空目录（早前一轮 `Start-Process` 继承了主仓 cwd 创建，未落任何文件；后续全部改用 `-WorkingDirectory wt-s41-base`）。

## 9. 线上库快照（验前 / 验后一致）

```
验前: spring_ai_rag_agent_manage flyway_max=7 applied=7 tables=12 chunks=645 new_tables=0
验后: spring_ai_rag_agent_manage flyway_max=7 applied=7 tables=12 chunks=645 new_tables=0
```
副本库（不受影响）：`_s41_base` flyway 13 / 18 表 / 645 chunk。

## 10. 未覆盖 / 局限

1. **首字延迟的统计效力不足**：10 题×3 轮无法排除 <10% 的劣化，只能排除"数量级回归"。§2 的架构证明才是"无劣化"的主证据。
2. **基线 559/679 本轮不可复现**：同题同脚本，默认配置本轮 meta P50≈567–691。已排除侧车、embedding 冷启动、召回段（`recall-test` 43–162ms）、DeepSeek 首包（157–341ms 正常）。结论是**该基线数字本身受 LLM 侧波动支配，不能作为硬阈值**；S41 的判定口径应落在 `meta` 段（会话+召回）与 §2 的结构证据上。建议组长把 `docs/s41-baseline.md` 的 559/679 标注为"单次采样，非阈值"。
3. 未做 GPU OCR（S39/S40）路径验证 —— 不在本单范围。
4. `size_vram` 与 WDDM 换页：本轮以 `free_mib`（`torch.cuda.mem_get_info`）+ nvidia-smi 取 min 为准，未单独跑 `torch.cuda.mem_get_info()` 直读脚本。

## 11. P2（记录，不阻塞）

- **P2-1（流程）**：主仓 `GpuBudgetGuard.java` 在"代码冻结"后仍有改写（13:59:29），且**早于**它的 jar（13:56:18）。这会让自测数字与实际代码脱节。建议沿用"S47 已定的纪律"：提交/交付前对最终代码态重跑全量，且 jar mtime 必须晚于最后一次源码改动。
- **P2-2（文档）**：`docs/s41-gpu-switch.md` §5 把注入①写成 `stub_sidecar.py cuda 1000 8011 0`（端口 8011、默认 `LOADED="1"`）。桩的 `LOADED` **默认是 "1"**，漏写末位 `0` 会得到 `model_loaded=true` → 地板 800 → `free=1000` **放行**，注入①当场失效。已在 worktree 的 doc 里核对到末位 `0` 有标注，但建议把"漏写即失效"写成显式警告。
- **P2-3（可观测性）**：`recall-test` 响应体不含 `rerankedCount`（只有 `tailTruncated` 与 `hits[].rerankScore`），验收只能靠日志+`rerankScore!=null` 双证。建议后续把 `rerankedCount` 加进 `RecallResult`（纯追加）。
- **P2-4（配置）**：`app.gpu.sidecar-endpoint` 这个键**不存在**——侧车地址实际由 `app.retrieval.rerank.endpoint` 决定（`GpuProbe` 构造里读 `retrievalProps.getRerank().getEndpoint()`）。传 `--app.gpu.sidecar-endpoint=...` 会被静默忽略（我第一轮踩到，表现为探测打到 8010）。建议在 doc 的注入命令里明确用 `--app.retrieval.rerank.endpoint`。

## 12. 清理证据

- 8095 / 8013 / 8015 均无监听（`Get-NetTCPConnection` 复检为空）。
- 8088 / 5173 / 8089 / 8090 / 8091 / 8092 / 8094 / 8010–8015 全部无监听。
- `nvidia-smi` 回到 2496 MiB / 3499 MiB（侧车已退）。
- worktree `git status`：仅 `docs/s41-baseline.md`、`docs/s41-verify.md`、`docs/s41-gpu-switch.md` 三个未跟踪文档 + S41 源码改动（未 commit / 未 push）。
