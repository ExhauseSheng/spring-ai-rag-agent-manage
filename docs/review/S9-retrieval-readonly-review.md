# P1.1-S9 只读交叉审查：G1/G2/G3/S7 检索链路

> 范围：`admin/.../retrieval/*`、`recall/RecallService.java`、`recall/dto/RecallResult.java`、
> `chunk/VectorSyncService.java`、`application.yml` / `application-e2e.yml`、`src/test/.../retrieval/*`、`RecallServiceTest`
> 方式：只读。**未修改任何产品代码、未提交**。行号基于当前工作区（含 Claude 未提交的 G1/G2/G3/S7 改动）。

**快照锚点**（工作区在审查期间被 Claude 的 S10 并行修改，行号会漂；以下内容哈希是本审查实际读取的版本）：

| 文件 | git hash-object（前 10 位） | 行数 |
|---|---|---|
| `MilvusV2IndexService.java` | `89cbad84b7` | 274 |
| `RetrievalAdminController.java` | `a97e2e7337` | 41 |
| `HybridRetrievalService.java` | `d0cb823420` | 222 |
| `RecallService.java` | `6920d035e3` | 355 |
| `HttpRerankClient.java` | `b82964eb94` | 102 |
| `RetrievalProperties.java` | `df98660394` | 176 |
| `VectorSyncService.java` | `4abce75ba5` | 307 |

若某行号已对不上，用方法名定位（本审查每条都以方法名为主锚点）。
**复核状态**：以上 7 个文件在 S10 完成后（01:0x）已逐条复核；本审查交付时行号与哈希一致。Claude 后续的 S8/S11 改动**不在此快照范围内**。

## 总判断：**需先修 2 项后提交**（RV-001 P1、RV-002 P1）；RV-011 降为 P2（口径需改，不阻塞）

无 P0（无越权、无注入、无 500 面、无数据破坏）。两个 P1 都是**生产可运维性**问题：一个让 rebuild 永久卡死在 RUNNING、一个让 hybrid 在重启后静默失效。两项都不影响当前默认配置（`mode=vector`）的正确性，因此**不阻塞评测结论**，但作为 `feature/p1.1` 的交付物应当在合并前修掉。**RV-011（S10 新规则）经数据核对后降为 P2**：等权下它是空操作，既救不回 P02 也没恶化拒答；但口径上不应称其为"通用规则"，详见该条。

## 问题清单

### RV-001（P1）rebuild 状态机可与真实执行脱节 → 永久 RUNNING，且 409 互斥可被穿透

**位置**：`MilvusV2IndexService.java:97-107`（`@Async rebuildAsync` → `rebuild()` 里 `progress.set(RUNNING)`）、`MilvusV2IndexService.java:151-154`（`isRunning()` 读 `progress`）、`RetrievalAdminController.java:31-38`

**证据链**：

1. `rebuildAsync()` 是 `@Async("parseExecutor")`，而 `parseExecutor` 是 **core=2 / max=4 / queue=100 / CallerRunsPolicy**（`AsyncConfig.java:21-29`）。
2. `RUNNING` 不是由提交方设置的，而是**由异步线程进入 `rebuild()` 第一条语句时**才 `progress.set(RUNNING)`（第 107 行）。
3. 因此从 `POST /rebuild` 返回（`STARTED`）到异步线程真正启动之间，`progress.state()` 仍是上一次的 `DONE`/`IDLE` → `isRunning()` = **false**。
4. `CallerRunsPolicy` 下若队列已满（100 个排队任务，解析期间完全可能），`rebuildAsync()` 会**在 HTTP 请求线程里同步执行**——那就更糟：请求线程阻塞 20s+，且这段时间里 `RUNNING` 已置上（算运气好）。
5. 但真正的问题是第 3 条：**并发两个 rebuild 请求**，第 2 个在窗口期（毫秒级，但评测/运维脚本连点两下就是常态）通过 `isRunning()==false` 检查，也提交一个异步任务。两个 `rebuild()` 并发执行：`dropIfExists()` + `createCollection()` 互相踩，一个线程正在 `insert` 的集合可能被另一个线程 `drop` 掉 → 大批 `failedBatches`，甚至 `DONE` 但 `inserted` 远小于 `expected`。
6. 更常见的后果：若异步线程在拿到 `parseExecutor` 之前进程重启（或线程池拒绝后未执行），`progress` 永远停在 `RUNNING`，**后续所有 rebuild 都被 409 挡住，且没有任何超时/复位机制**。`currentProgress()` 只能读，不能清。

**影响**：rebuild 是 v2 索引的唯一建库入口。卡在 RUNNING = hybrid 永久不可用（除非重启进程）。

**建议修法**（不改，供 Claude）：
- 用 `AtomicBoolean running` 做 CAS：`if (!running.compareAndSet(false, true)) return 409;` 在**提交异步任务之前**（Controller 或 `rebuildAsync` 的同步段）完成抢占，`finally` 里 `running.set(false)`。
- 用 `long runningSince` + `isRunning()` 里判 `now - runningSince > timeoutMs`（如 10 分钟）视为僵死，允许重新抢占。
- `CallerRunsPolicy` 对 rebuild 不合适：rebuild 是重任务，应给独立 executor 或用 `AbortPolicy` + 明确 503「系统繁忙」，避免把 20s 压到 HTTP 线程上。

---

### RV-002（P1）`markReadyIfCollectionExists()` 无任何调用点 → 进程重启后 hybrid 静默失效

**位置**：`MilvusV2IndexService.java:82-94`（方法定义）；全仓搜索调用点：**只有单测**（`MilvusV2IndexServiceTest.java:146,150`）

**证据**：`Get-ChildItem src -Recurse *.java | Select-String "markReady"` 只命中定义与测试，主代码零调用。`RetrievalConfig.java` 里也没有 `@PostConstruct` / `ApplicationReadyEvent` 监听。

**后果链**：
1. `ready` 初始为 `false`（第 60-61 行 `new AtomicReference<>(…"IDLE")`；`ready` 见第 76 行前的字段声明）。
2. 只有 `rebuild()` 第 130 行会把 `ready` 置 `true`。
3. 重启进程 → `ready=false` → `tryInsertBatch` 第 219-221 行立刻 `return false`（双写全部静默跳过）；`HybridRetrievalService` 不检查 `ready`，直接去查 v2 集合（集合其实还在 Milvus 里）→ 检索**能返回结果**，但新增/编辑的分段**永远不会进 v2**。
4. 于是：hybrid 检索结果 = 重启时刻的 v2 快照，之后所有上传/编辑都查不到，而**没有任何告警**（双写失败只 `log.warn`）。
5. 更隐蔽的是：如果 v2 集合从未建过（首次部署开 hybrid），`ready=false` + 集合不存在 → `HybridRetrievalService.search` 抛 Milvus 异常 → `RecallService:133` 捕获后**降级纯向量** → 表面上"能用"，实际 hybrid 从未生效，日志里只有一句 `log.warn("hybrid 检索失败，降级纯向量")`。

**影响**：`APP_RETRIEVAL_MODE=hybrid` 的用户在重启后拿到的是**陈旧索引**，且无感知。这正是评测里 `kb_chunks_v2` 行数 == `document_chunk` 行数需要人工核对的原因。

**建议修法**：
- 加 `@EventListener(ApplicationReadyEvent.class)` 调用 `markReadyIfCollectionExists()`（v1 的 `VectorSyncService.backfillMissing()` 就是这个模式，`VectorSyncService.java:191`）。
- `HybridRetrievalService.search` 增加 `ready` 前置判断：未就绪直接抛出「v2 未就绪」让上层明确降级并**打 WARN 级别可告警日志**，而不是静默。
- 或在 `/api/admin/search/rebuild/status` 里暴露 `ready` 字段，让运维能看到。

---

### RV-003（P2）rebuild 回填 SQL 无注入面，但把「成功文档」口径写死在代码里，与 v1 双写口径有细微差异

**位置**：`MilvusV2IndexService.java:113-116`

**结论（回答第 1、6 条）**：SQL 是**纯字符串常量**，没有任何用户输入拼接，**无注入面**。参数来源只有 `props.getCollectionName()`（配置项，不进 SQL）。

但口径差异值得记一笔：
- rebuild 条件：`d.status='SUCCESS'`（**不看 `c.embedded`**）
- v1 补刷条件：`c.embedded = 0 AND d.status = 'SUCCESS'`（`VectorSyncService.java:197`）

两者**最终集合相同**（`embedded=0` 的分段也会被 rebuild 收进去，反而更全），所以 rebuild 的 `expected=645` 与 v1 一致这一点在实测中成立。但要注意：**rebuild 会收录 `embedded=0` 的失败分段**，而 v2 写入时 `tryInsertBatchInternal` 用 `embeddingModel.embed(texts)` 重新算向量，与 v1 的 `embedded` 标记无关——这是对的，只是**语义上 v2 的"就绪"不等于 v1 的"已嵌入"**，建议在类注释里写明，避免后续维护者误以为二者同义。

---

### RV-004（P2）`tryDeleteByFilter(field, value)` 是拼接 filter 的通用入口，目前调用点安全但接口本身可被误用

**位置**：`MilvusV2IndexService.java:237-243`

```java
client.delete(DeleteReq.builder()
        .collectionName(props.getCollectionName())
        .filter(field + " == \"" + value + "\"").build());
```

**现状**：3 个调用点（`VectorSyncService.java:150,165,180`）传的 `field` 是硬编码常量（`"id"`/`"doc_id"`/`"kb_id"`），`value` 是 `String.valueOf(Long)`——**当前不可注入**。

**风险**：这是 `public` 方法，参数无校验。未来若有人传 `field="id"`、`value="1\" or id != \"0"`，就是 Milvus filter 表达式注入（能删掉整个集合）。建议：把签名收窄成 `tryDeleteById/tryDeleteByDocId/tryDeleteByKbId` 三个方法，或对 `field` 做白名单 + 对 `value` 做 `^[0-9]+$` 校验。

---

### RV-005（P2）`RetrievalAdminController` 的 409 返回 HTTP 200，语义与全局异常处理不一致

**位置**：`RetrievalAdminController.java:33`

```java
return Result.error(409, "重建正在进行中，请稍后查询进度");
```

对比 `GlobalExceptionHandler.java:27-63`：那里都是 `ResponseEntity.status(401/403/405).body(Result.error(...))`，即 **HTTP 状态码与 body.code 一致**。

**后果**：前端/网关看 HTTP 200 会当成成功，`Result.error(409,...)` 只能靠前端业务层判断 `code`——但 Playwright E2E、curl 脚本、以及任何按 HTTP 状态码做重试/熔断的中间件都会误判。评测脚本里我用 `code==0` 判断是能过的，但这属于"知道内情才行"。

**建议**：改为 `ResponseEntity.status(409).body(Result.error(409, ...))`，与全站一致。

---

### RV-006（P2）rebuild 端点 20s 长请求的两个真实风险（回答第 9 条）

**位置**：`RetrievalAdminController.java:31-38`

1. **`CallerRunsPolicy` 会把它变成同步 20s**：队列满时 `rebuildAsync()` 在请求线程执行，HTTP 长连接挂着 20s+。若前面有 Nginx/网关（`proxy_read_timeout` 默认 60s，一般能过；但 `read_timeout` 15s 的配置就断）。更严重的是这 20s 里该 Tomcat 线程被占死。
2. **客户端断开不会中断 rebuild**：`@Async` 任务与 HTTP 无关，这本身是对的（好事），但客户端拿到超时后会**再点一次** → 撞上 RV-001 的窗口期问题。

**进度可查性**：`GET /rebuild/status` 返回 `RebuildStats`，含 `state/expected/inserted/failedBatches/startedAtMs/finishedAtMs/error` —— **可查，字段够用**。但：
- `inserted` 只在**全部完成后**才写入 `progress`（第 133 行）。RUNNING 期间 `inserted` 恒为 0，`expected` 也恒为 0（第 107 行 `new RebuildStats("RUNNING", 0, 0, ...)`）。**所以"进度"实际上只有一个 RUNNING 状态位，没有百分比**。645 行要 20s，20s 内用户看到的是"RUNNING 0/0"，与卡死无法区分——这正是 RV-001 的检测困难来源。
- 建议：回填循环里每批 `progress.set(new RebuildStats("RUNNING", rows.size(), inserted, failed, ...))`，让 `expected/inserted` 在运行中实时更新。

**失败可恢复性**：`FAILED` 后 `ready=false`，`progress` 停在 FAILED；再调 `POST /rebuild` 可以重来（`isRunning()` 为 false）—— **可恢复**。但若失败原因是 Milvus 挂了，`dropIfExists()` 会吞异常继续（第 156-167 行，`catch` 只 warn），然后 `createCollection()` 失败 → FAILED。此时**旧集合可能已被 drop 但新的没建起来**，v2 数据全丢，必须重新 rebuild。这是"drop → create"这个不可逆顺序的固有代价，建议类注释里显式写明「rebuild 失败会丢失 v2 索引，需重跑」。

---

### RV-007（P2）`Long → String` 全局序列化对新增字段的影响（回答第 4 条）：**无影响，但有一个易踩的坑**

**位置**：`JacksonConfig.java:34-42`

注册的是 `Long.class` / `long.class` / `BigInteger.class` 的序列化器。逐个核对新增字段：

| 字段 | 类型 | 是否被转成字符串 |
|---|---|---|
| `RecallResult.traceId` | `Long`（包装） | **是** → 输出 `"traceId":"2129..."` |
| `RecallResult.topN` | `int`（基本） | 否 → 数字 |
| `RecallResult.threshold` | `double` | 否 → 数字 |
| `Hit.score` | `double` | 否 → 数字 |
| `Hit.chunkSeq` | `int` | 否 → 数字 |
| `Hit.docId` / `Hit.chunkId` | `Long` | **是** → 字符串（与既有 id 口径一致，正确） |
| `Hit.fusionScore` / `Hit.rerankScore` | `Double`（包装） | 否 → 数字 |
| `RebuildStats.expected/inserted/failedBatches` | `int` | 否 → 数字 |
| `RebuildStats.startedAtMs/finishedAtMs` | `long`（基本） | **是** → **字符串** |

**唯一需要留意的是 `startedAtMs/finishedAtMs`**：它们是 `long`，会被 `ToStringSerializer` 转成 `"1766..."`。这不是 bug（19 位毫秒时间戳确实超 JS 安全整数），但如果前端拿它做 `new Date(Number(x))` 要记得转。**评分/延迟字段（double/Double）都不受影响**，这一点你担心的方向是对的但结论是安全的。

**老契约兼容**：`RecallResult(3参)` / `(4参)` / `Hit(7参)` / `Hit(9参)` 全部保留为显式构造器，**源码兼容**。但 `record` 新增组件会让**二进制兼容**断掉（`record` 的 canonical constructor 签名变了）——目前没有第三方 jar 依赖这些 DTO，可接受。

---

### RV-008（P2）HttpClient 复用正确，但 `RerankService` 的熔断在"成功"时不清 `circuitOpenUntil`

**位置**：`HttpRerankClient.java:34-37`、`OllamaQueryRewriteClient.java` 构造函数、`RerankService.java:62-100`

**资源（回答第 5 条）**：两个 client 都在**构造函数里建一次** `HttpClient.newBuilder()...build()`，字段持有 → **复用正确，无泄漏**。`connectTimeout` 分别取 `min(500, timeoutMs)` / `min(200, timeoutMs)`，比请求超时小，设计正确。没有自建线程池（JDK HttpClient 内部共享），无执行器泄漏。

**熔断线程安全**：`consecutiveFailures` 是 `AtomicInteger`、`circuitOpenUntil` 是 `AtomicLong` → **单变量的读写是原子的**。但存在一个良性竞态：
- 线程 A 失败第 3 次 → `circuitOpenUntil.set(now+60s)` → `consecutiveFailures.set(0)`
- 线程 B 同时失败第 4 次（在 A 的 set 之前读到 3，`incrementAndGet` 得 4）→ 又 `set(now+60s)`，无害
- 但若线程 B 在 A `set(0)` **之后** `incrementAndGet` 得 1 → 计数被"重置"成 1，下一次失败才 2 → 熔断延迟 1 次。**不致命**（最多晚一次失败熔断）。

**真正的语义缺口**：`rerank()` 成功时只 `consecutiveFailures.set(0)`（第 82 行），，**没有清 `circuitOpenUntil`**。这没问题（熔断窗口内根本不会走到 client），但意味着**熔断是"固定 60s 冷却"，不是"半开探测"**：60s 到了直接全量放行，若 sidecar 仍挂，又要连续失败 3 次才重新熔断 → 60s 周期里有 3 次请求吃满超时（2000ms×3（P1.1-S10 后默认超时已由 900 改 2000））。建议加分半开状态（到窗口末尾放 1 个探测请求）。

---

---

### RV-009（P2）`QueryRewriteService` 的缓存与规则短路正确，但 `max-variants` 是死配置

**位置**：`RetrievalProperties.java:147`（`maxVariants` 定义）、`RetrievalProperties.java:165-166`（getter/setter）

全仓搜索 `getMaxVariants` → **只在 `RetrievalProperties` 自身出现，零使用**。类注释写"1 = 只改写不多发；>1 时多路检索后 RRF 合并"，但**功能未实现**。这是一个"文档承诺了但代码没做"的配置项，容易误导运维以为调大就能多路召回。

**建议**：要么实现，要么从 `RetrievalProperties` 和 `application.yml` 里删掉（当前 yml 里写了 `max-variants: 1`）。

---

### RV-010（P2）e2e 的 `kb_chunks_v2_e2e` 会让 hybrid 在 e2e 下**静默降级**（回答第 8 条）

**位置**：`application-e2e.yml:26-28` + RV-002

`application-e2e.yml` 把 `app.retrieval.collection-name` 覆盖为 `kb_chunks_v2_e2e`，但 **e2e 从不会调 rebuild**（没有这个测试），且 `markReadyIfCollectionExists` 无调用点 → `ready=false`。若 e2e 里把 `APP_RETRIEVAL_MODE=hybrid`，`HybridRetrievalService.search` 会查一个不存在的集合 → 抛异常 → `RecallService:133` 降级纯向量 → **E2E 全绿，但 hybrid 一次都没测到**。

**这也是我 S5 评测没用 e2e profile 的原因**（我用 local profile + 真实 `kb_chunks_v2`）。

**建议**：e2e 里若要覆盖 hybrid，必须在 setup 阶段调 rebuild（并等待 DONE）；否则应在 e2e 配置里注释明确「e2e 不覆盖 hybrid，collection-name 覆盖仅为隔离 v1 不污染」。当前**默认配置一致性没问题**：`mode: vector` / `rerank.enabled: false` / `dense-weight: 1.0` / `query-rewrite.enabled: false` 四项在 `application.yml` 与代码默认值（`RetrievalProperties`）中**逐项一致**，e2e 只覆盖了 `collection-name`。

---

### RV-011（P2，**S10 新增代码**）「每路 top1 保席位」不受 threshold 约束；实测在 S4 数据上是**空操作**

**位置**：`HybridRetrievalService.java:144-204`（`fuse(..., boolean seatTop1)`），开关 `app.retrieval.channel-top1-seat`（默认 true）

**先纠正一条我最初写错的判断**：我原以为它会恶化 no_answer（把 BM25 top1 顶成头条）。**核完 S4 落盘后不成立**——等权（w=1:1）下，任一通道第 1 名的融合分下限是 `1/(k+1)`，而任何「双列表共现」项最多 `2/(k+2)`；两条 top1 天然落在前 2 位。逐题核对 5 道 no_answer：

| 题 | 输出 #1 | 输出 #2 | 两路 top1 位置 |
|---|---|---|---|
| NA-01 | dense `1/61` | bm25 `1/61` | 已在 #1/#2 |
| NA-02 | 共现项 `2/61+1/63`（两路 1/3 或 3/1，无法唯一反解） | 1/61 | 两路 top1 分列 #1/#2 |
| NA-03 | 同一 chunk 两路都是 #1（`2/61`） | 1/62 | 已在 #1 |
| NA-04 | dense `1/61` | bm25 `1/61` | 已在 #1/#2 |
| NA-05 | dense `1/61` | bm25 `1/61` | 已在 #1/#2 |

→ **5/5 都是空操作**。这也解释了为什么它救不回 P02（见 `docs/eval/p02-seat-arithmetic.md`）。

**仍然成立的两条（所以保留此条，但降为 P2）**：
1. **席位绕过 threshold**：`dense` 路在 `search()` 里被 `c.score() >= threshold` 过滤（`HybridRetrievalService.java:78`），但 `sparse` 路**不过滤**。`sparse.get(0)` 若是余弦相似度低于阈值的无关分段，仍会被强制放到第 2 位。语义上等于「保席位优先于相关性门槛」。等权下这种情况本来就已进 top5，影响有限；但如果将来把 `dense-weight` 调低（S2 实测 0.7:1 时 direct 掉到 0.500），这条会放大 BM25 噪声。
2. **只在等权下"看起来无害"**：这条规则的收益高度依赖权重。它不是"通用抗 RRF 位置偏差"，而是"在特定权重下恰好无事发生"。**报告里不宜写成「通用规则、不算调参」**，更准确的说法是「等权下的无害补丁 + 未来调权时的安全带」。

**建议**：保留实现（有用例、开关默认 true 也无害），但报告口径改掉，并给席位加一条 `fusedScore >= 1/(k+topN)` 的软门槛，避免它在降权场景下把噪声顶上去。

---

## 测试真实性（第 7 条，重点）

整体评价：这批测试**质量高于平均**——`RerankServiceTest` 与 `HybridRetrievalServiceTest` 都是**纯函数/状态机断言**，不依赖 mock 调用次数来"证明"行为；`RecallServiceTest` 的 rerank 接线用例**真的验证了顺序变化**（见下）。但仍能挑出 **3 个"看似测了其实没测到"** 的用例：

### T-1（最严重）`MilvusV2IndexServiceTest.rebuildOnlyCountsChunksOfSuccessDocuments`

**位置**：`MilvusV2IndexServiceTest.java:108-127`

它断言的是 `sql.getValue().contains("d.status = 'SUCCESS'")` —— **只验了 SQL 字符串里有没有这几个字**。而 `stubDbRows(2)` 返回的 2 行是**测试自己造的**，与 SQL 的 WHERE 子句毫无关系（`when(jdbc.queryForList(anyString())).thenReturn(rows)`）。也就是说：**把 SQL 改成 `WHERE 1=1`，只要注释里还留着那串字符，测试依然绿**。

它没有验证的核心语义是：`FAILED` 文档的分段**不应该**出现在 `stats.expected()` 里。要真验，得传一个会按 SQL 参数返回不同结果的 mock（或用真实 H2/MySQL 跑一次 SQL）。

### T-2 `MilvusV2IndexServiceTest.rebuildIsIdempotentAcrossRuns`

**位置**：`MilvusV2IndexServiceTest.java:77-93`

"幂等"断言只有两条：`second.state()=="DONE"` 且 `verify(client, times(2)).dropCollection(...)`。它**没有断言第二次结果的 expected/inserted**，也没验证"第二次跑的集合内容与第一次相同"。把 `dropIfExists` 改成只在第一次 drop（第二次跳过），把 `createCollection` 改成 `if not exists` 才建 —— 测试照样绿，但它已经不是幂等重建了。**这条测试证明的是"调了两次没抛异常"，不是幂等。**

### T-3 `QueryRewriteServiceTest.lruEvictsBeyondCapacity`

**位置**：`QueryRewriteServiceTest.java:109-120`

只断言 `cacheSize()==2`。但 `cacheSize()` 是 `cache.size()`，而 `LinkedHashMap` 的 `removeEldestEntry` 一旦写错（比如 `return size() >= size` 恒 false），size 会因为 3 次 put 变成 3 —— 这条能抓到。**真正抓不到的是 LRU 语义**：evict 的是不是"最久未用"的那条。要验 LRU 得检查第 1 条是否被逐出（通过"再查第 1 条会重新触发 client"来间接验证），当前用例只验了容量上限。

**另外两个"边界但可接受"**：
- `RerankServiceTest.timeoutOrErrorFallsBackToOriginalOrder` 用 `HttpTimeoutException` 模拟超时，但**没验证"真的用满了 timeoutMs"**——`RerankService` 本身不管超时（`HttpRerankClient` 才管），所以这条测的是"异常→原序"，是真实的降级契约，**OK**。
- `HybridRetrievalServiceTest.thresholdOnlyFiltersDenseCandidatesNotFinalOrder` **自己先 filter 了 dense**（`denseRaw.stream().filter(...)`），然后传给 `fuse()`。它验证的是 `fuse()` 的纯函数行为，**没验证 `search()` 里那行 `dense = dense.stream().filter(...)`**。这条属于"测了下游没测上游"，但下游是纯函数、上游只有一行，风险低。

### 正面确认：`RecallServiceTest` 的 rerank 接线**真的验了顺序变化**

`RecallServiceTest.java:304-326`（`rerankEnabledExpandsCandidatesAndReordersHits`）：
- stub 检索返回 `[11(0.9), 22(0.8)]`（顺序 11→22）
- rerank mock 返回 `order=[1,0]`（逆序）
- 断言 `hits` 为 `[22L, 11L]` 且 `rerankScore` 分别 `5.0/1.0`

这**真实验证了"顺序被改变 + 分数对齐 + rank 重编号"**，不是只验调用次数。`rerankTruncatesToTopN`（第 440-453 行）同样真实：stub 3 条、rerank 逆序、`topN=2` → 断言 `[33,22]`。**这两条是合格的。**

唯一缺口：**没有一条测试覆盖 `charBudget` 的截断循环**（`RecallService.java:196-209`）。`char-budget` / `max-doc-chars` 是 S5 里决定质量生死的参数，但 0 条单测。若预算算错（比如 `k` 停在 0），rerank 会拿到空列表 → `RerankService.rerank` 第 64 行 `documents.isEmpty()` 直接返回原序，**静默不 rerank**，测试也发现不了。

---

## 逐条结论（对应任务 9 问）

| # | 问题 | 结论 |
|---|---|---|
| 1 | rebuild SQL 注入面 / ADMIN-only / 并发触发 | SQL **无注入面**（纯常量字符串 `MilvusV2IndexService.java:113-116`）。`@PreAuthorize("hasRole('ADMIN')")` 在类级（`RetrievalAdminController.java:22`），配合 `SecurityConfig` 的 `@EnableMethodSecurity`（`SecurityConfig.java:28`）**真生效**；JWT 只发 `ROLE_<role>`（`JwtAuthFilter.java:71`），`admin` 角色为 `ADMIN`（`AdminBootstrapRunner.java:67`）→ **ADMIN-only 成立**。并发触发 **有窗口期** → RV-001。 |
| 2 | rebuild 状态机竞态 / 409 可靠性 / ready 误置真 | `progress`/`ready` 都是 `AtomicReference`/`AtomicBoolean`，**单写可见性 OK**；但 `RUNNING` 置位晚于提交 → 409 有**毫秒级穿透窗口**（RV-001）。`ready` **不会**在失败后误置真（`FAILED` 分支第 138 行显式 `ready.set(false)`；`DONE` 分支第 130 行才置 true，且在全部 insert + flush 之后）—— 这一条**没问题**。 |
| 3 | 降级路径 / 熔断线程安全 | hybrid 异常 → `RecallService:133` catch → 纯向量，**不 500**；rerank 超时/非200/条数不匹配 → `RerankService` catch → 原序，**不 500**；query-rewrite 超时/空/非200 → `QueryRewriteService` catch → 原 query，**不 500**。三条**都成立**。熔断计数用 `AtomicInteger`/`AtomicLong`，**线程安全**；但有良性竞态 + 无半开探测（RV-008）。延迟放大：hybrid 失败时**会**多跑一次 v1（多一次 embedding + Milvus 查询），但受同一 `topN` 约束，**不放大到超时级**。 |
| 4 | 契约兼容 / Long→String | 老构造器全保留，**源码兼容**；`record` 增组件破坏二进制兼容（无外部依赖，可接受）。Long→String **只影响 `traceId`/`docId`/`chunkId`/`startedAtMs`/`finishedAtMs`**，**不影响** `score`/`fusionScore`/`rerankScore`/`threshold`/`topN`（详见 RV-007）。 |
| 5 | HttpClient 复用 / 泄漏 | 两个 client 均**构造期建一次、字段持有**，**复用正确**；无自建线程池；`connectTimeout < requestTimeout` 设计正确。**无泄漏**。 |
| 6 | v1/v2 双写一致性 | v2 批量写失败只 `log.warn` 并 return false（`MilvusV2IndexService.java:222-233`），且**返回 false 被忽略**（`VectorSyncService.java:263-266` 不检查返回值）→ **会长期不一致**。级联删除**覆盖到位**：chunk（`VectorSyncService.java:150`）、doc（`:165`）、kb（`:180`）三级都有 v2 删除；`KnowledgeBaseService.delete` 也走 `removeKb`（`:239`）。**但 v2 的删除失败同样只 warn**，残留靠 DB 联查兜底。核心缺口是 RV-002（重启后双写直接停摆），比"偶发失败"严重得多。 |
| 7 | 测试真实性 | 见上。**3 个"看似测了其实没测到"**：T-1（SQL 只验字符串）、T-2（幂等只验调两次）、T-3（LRU 只验容量）。`RecallServiceTest` 的 rerank 接线**是真断言**（验证了 `[11,22]`→`[22,11]`）。**缺口**：`charBudget` 零覆盖。 |
| 8 | 配置一致性 / e2e 静默降级 | 四项默认值（`mode=vector`/`rerank=false`/`dense-weight=1.0`/`query-rewrite=false`）在 `application.yml` 与 `RetrievalProperties` 中**逐项一致**。e2e 的 `kb_chunks_v2_e2e` **会**让 hybrid 静默降级（RV-010），但当前 e2e 不跑 hybrid，**实际无影响**。 |
| 8c | 【S10 新增】每路 top1 保席位 | **等权下是空操作**（5/5 no_answer 题两路 top1 已在前 2）；但 `sparse` 路不受 threshold 约束，降权场景下会把低相似噪声顶到第 2 位。既救不回 P02，也不改善拒答（0.0）。降为 P2，详见 RV-011。 |
| 9 | rebuild 可运维性 | **进度只有状态位，无百分比**（RV-006）；**会卡死在 RUNNING**（RV-001）；失败**可恢复但会丢 v2**（RV-006）。客户端断开不中断 rebuild（正确的设计），但会诱发重复点击 → 撞 RV-001。 |

## 可提交判断

- **当前默认配置（`mode=vector` + `rerank=false` + `query-rewrite=false`）下**：**可提交**。所有这些路径与 S5 评测的 0.64 基线圈一致，且 RV-001/RV-002 在 vector 模式下**不会触发**（不调 rebuild、不双写）。
- **若要在 `feature/p1.1` 里宣称 hybrid 为"一键可开"**：**需先修 RV-002**（否则一重启就静默失效），**强烈建议同时修 RV-001**（否则 rebuild 卡死 = hybrid 永久不可用），；S10 的席位规则建议补一条软门槛（RV-011，口径见该条）。
- **RV-003~RV-010**：P2，可随后跟进，不阻塞合并。
- **RV-011**（S10 新规则）：若 S10 合入，建议同批处理；否则报告里必须明确认领「hybrid 下拒答误报率 100%、席位规则会放大误报」这一事实。

**一句话**：**代码质量本身是好的（降级路径三条全对、无注入、无越权、无 500 面）；问题集中在"hybrid 是 experimental，但它的运维配套设施（启动就绪检测、rebuild 状态机）没跟上实验性定位"**。建议修 RV-001/RV-002 再合并，其余（含 RV-011 口径）留 issue。
