# S43 补验报告（独立复核 + 真机验证，只验不改码）

## 0. 验收快照
| 项 | 值 |
|---|---|
| worktree | `D:\ai-project\wt-s43`（detached） |
| HEAD | `a8c5c36fae8977346ad9af22c83aef75e6ad2d0e` |
| 冻结 jar | `spring-ai-rag-agent-manage-admin/target/spring-ai-rag-agent-manage-admin-0.0.1-SNAPSHOT.jar` |
| jar SHA256 / mtime | `C566F760F16AF32878A62B7453147BEDC2A8DC2DE3D5C3ED957D8B381430F4C5` / `2026-12-22 00:33:29` |
| 最后一次源码改动 | `UserService.java 00:32:39`（早于 jar 打包 00:33:29，已对齐） |
| 端口 | 后端 8092、前端 8012 |
| 副本库 | `spring_ai_rag_agent_manage_s43`（完整 DDL 克隆，含 18 表；保留可复验） |
| Milvus 集合 | `kb_chunks_s31` / `kb_chunks_v2_s31`（复用开发留下的，各 645） |

jar↔源码一致性：解包 `BOOT-INF/classes` 后 `javap -p` 确认 `GlobalExceptionHandler.handleClientDisconnected(AsyncRequestNotUsableException)` 存在、`UserService.update/updateStatus/delete`、`ChunkService.list` 签名均与源码一致（非仅凭 mtime）。

**结论：不通过（1×P1）。** 其余三项 PASS，测试 331 全绿。

---

## 1. 四项逐条

### 1) 管理员自我锁死 —— PASS
接口实测（`admin`=`2128740428594843649`，另建 `s43admin2`=ADMIN、`bd36129`=USER）：

```
1a 自降 ADMIN->USER: (400, '{"code":400,"message":"不能修改管理员的角色","data":null}')
1a' 降后仍可登录: 200      1a'' 降后仍可调管理接口(GET /api/users): 200
1b 降另一 ADMIN:     (400, '{"code":400,"message":"不能修改管理员的角色","data":null}')
1c USER->ADMIN:      (200, {..."role":"ADMIN"...})
1c' 再降回 USER:      (400, '{"code":400,"message":"不能修改管理员的角色"...}')  ← 见下方 P2-1
1d 仅改昵称(ADMIN目标/自己): (200, {..."nickname":"超级管理员","role":"ADMIN"...})
1d' 仅改昵称(普通用户):      (200, {..."nickname":"普通用户改昵称",...})
1e updateStatus 停用 ADMIN: (400, '{"code":400,"message":"不能停用管理员"...}')
1f updateStatus 停用自己:    (400, '{"code":400,"message":"不能停用管理员"...}')
1g delete ADMIN:            (400, '{"code":400,"message":"不能删除管理员"...}')
1h delete 自己:              (400, '{"code":400,"message":"不能删除管理员"...}')
```
代码位置：`UserService.java:112`（目标 ADMIN 降级）、`:116`（改自己），`changed` 为假时放行。
注：1f/1h 是既有 `updateStatus`/`delete` 的门先命中（同为 400，口径一致），属可接受行为。

### 2) 分页溢出 —— PASS
`GET /api/documents/2130619831402708993/chunks?page=N`（255 条分片）：

```
page=1           -> HTTP 200  code=0    msg=success        total=255
page=0           -> HTTP 400  code=400  msg=页码需从 1 开始
page=-1          -> HTTP 400  code=400  msg=页码需从 1 开始
page=2147483647  -> HTTP 400  code=400  msg=页码过大
page=107374183   -> HTTP 200  code=0    msg=success        total=255   (offset=2147483640 < MAX)
page=21474836    -> HTTP 200  code=0    msg=success        total=255
```
冻结 jar 日志 `ERROR`/`SQLSyntaxError`/`You have an error in your SQL syntax` 计数 = 0（整份日志 59 行，唯一 1 条 WARN 是 DeepSeek 温度参数提示）。
代码：`ChunkService.java:56`（`page<1`→400）、`:59-62`（`long offset` + `>Integer.MAX_VALUE`→400）。

### 3) session 建表归位 —— **不通过（P1，见缺陷）**
配置值逐个核对：
- `application.yml:54-60`：`spring.ai.session.repository.jdbc.initialize-schema: never` —— 正确前缀，默认已改 `never`；(父版本 `a8c5c36^` 为 `always`)。
- `application-e2e.yml:11-14`、`application-local.yml.example:5-8`、`src/test/resources/application-test.yml:3-6`：均写成 **`spring.session.repository.jdbc.initialize-schema: always`（缺 `.ai`）**。

证据（三组实验，全部全新空库、`flyway=false`、profile=e2e）：
| 实验 | 启动 | 结果 |
|---|---|---|
| A 现状（e2e yml 原样） | Started 8.33s，0 ERROR | `tables=0`，`ai_session*=0` → **覆盖未生效** |
| B 加 `--spring.ai.session.repository.jdbc.initialize-schema=always` | Started 8.99s | `tables=3`，`ai_session*=3` → **正确前缀才生效** |
| C e2e + flyway=true（业务表齐全） | Started 10.67s，应用 13 个迁移 | `tables=15`，`ai_session*=0` |

前缀实证：解包 starter `spring-ai-autoconfigure-model-session-jdbc-2.1.0.jar`，`javap -v JdbcSessionRepositoryProperties`：
```
#22 = Utf8               spring.ai.session.repository.jdbc
RuntimeVisibleAnnotations: value="spring.ai.session.repository.jdbc"
```
**后果（已实测）**：V1–V13 迁移建完 15 张业务表的全新库 + e2e profile 启动后访问会话接口：
```
GET /api/knowledge-bases/900000000000000001/chat-session -> HTTP 500 {"code":500,"message":"系统错误"}
ERROR ... org.springframework.jdbc.BadSqlGrammarException: bad SQL grammar [SELECT s.id, s.created_at, ...
       FROM AI_SESSION s WHERE s.id = ?]
Caused by: java.sql.SQLSyntaxErrorException: Table '...noai.ai_session' doesn't exist
```
即 local/e2e/test 在新库上**不再自动建 AI_SESSION 表**，应用能起但首次会话持久化即 500。commit message「三个 profile 各自显式覆盖为 always」不成立。
默认 profile（never）路径：表已存在时照常可用 —— 上述 8092 起在 `_s43`（`ai_session` 6 行、`ai_session_event` 39 行）上 `GET /chat-session → 200`、`POST(reset) → 200 messages:[]`。

### 4) 断连日志降噪 —— PASS
真 Chrome + Playwright（`channel:chrome, headless:true`），前端 8012 → 后端 8092，发出后 2.6s（已渲染 609 字）关闭页面：
```
INFO ... SseChatStreamSink : SSE 发送失败，按客户端断开处理 event=delta reason=ServletResponse failed to flushBuffer: java.io.IOException: 你的主机中的软件中止了一个已建立的连接。
INFO ... ChatService       : 流式问答客户端断开，取消上游订阅 kbId=... sessionId=...
```
grep `AsyncRequestNotUsableException|No converter|\sERROR\s` → **0 命中**。

---

## 2. 变异验证（红绿原文）

**UserService 两道门**（只改 worktree 临时副本，验完还原，SHA256 与备份逐字节一致 `8B8F8ADA…B73F928`）：
把 `if (targetAdmin && !newAdmin)`、`if (changed && id.equals(currentUid()))` 改成 `if (false)` 后：

```
[ERROR] Tests run: 4, Failures: 2, Errors: 0, Skipped: 0, Time elapsed: 2.009 s <<< FAILURE!
[ERROR] ...UserServiceRoleGuardTest.changingOwnRoleRejected -- Time elapsed: 0.019 s <<< FAILURE!
Expecting code to raise a throwable.
	at ...UserServiceRoleGuardTest.changingOwnRoleRejected(UserServiceRoleGuardTest.java:79)
[ERROR] ...UserServiceRoleGuardTest.demotingAdminRejected -- Time elapsed: 0.004 s <<< FAILURE!
Expecting code to raise a throwable.
	at ...UserServiceRoleGuardTest.demotingAdminRejected(UserServiceRoleGuardTest.java:68)
[INFO] BUILD FAILURE
```
还原后：
```
[INFO] Tests run: 4, Failures: 0, Errors: 0, Skipped: 0 -- in ...UserServiceRoleGuardTest
[INFO] BUILD SUCCESS
```

**GlobalExceptionHandler 降噪**（变异剔除 `handleClientDisconnected` 方法后重打 jar、起 8092、同一断连脚本）：
```
54: ERROR ... GlobalExceptionHandler : Unhandled exception
56: org.springframework.web.context.request.async.AsyncRequestNotUsableException: Servlet container error notification for disconnected client
142: org.springframework.http.converter.HttpMessageNotWritableException: No converter for [class ...common.Result] with preset Content-Type 'text/event-stream'
```
→ 证明该降噪分支确实在起作用（还原后同一脚本 0 ERROR）。

新增 17 条用例真实性抽查：`UserServiceRoleGuardTest` 断言具体中文提示 + `verify(never()).updateById(...)`；`ChunkServicePagingTest` 断言 400/消息；`GlobalExceptionHandlerDisconnectTest` 用真实 `AsyncRequestNotUsableException`。无「只断言不抛异常」的空测试。

---

## 3. 回归与数据纪律
- `mvn -o -pl spring-ai-rag-agent-manage-admin -am test`（`-DargLine='-Xms128m -Xmx640m -XX:MaxMetaspaceSize=320m'`）→ **`Tests run: 331, Failures: 0, Errors: 0, Skipped: 0`，BUILD SUCCESS**（surefire 00:26:01，晚于最后源码改动前的版本；还原后单独复跑 `UserServiceRoleGuardTest` 4/4 绿）。
- `npm run build` → **EXIT 0**（`✓ built in 7.21s`）。
- 线上库 `spring_ai_rag_agent_manage` 前后一致：`flyway MAX=7 / 12 表 / document_chunk=645`；无 `qa_trace` / `eval_*` / `qa_feedback`；全程零 DDL/INSERT。
- 默认四项：`mode=vector`、`rerank.enabled=false`、`dense-weight=1.0`、`query-rewrite.enabled=false` —— `RetrievalProperties` 未在 S43 改动，配置默认未变。

---

## 4. 缺陷与建议（只报告，未落任何代码）

### P1 session profile 前缀写错（`spring.session` → 应 `spring.ai.session`）
- 位置：`application-e2e.yml:11-14`、`application-local.yml.example:5-8`、`src/test/resources/application-test.yml:3-6`
- 触发：新库（无 `ai_session*`）+ 上述任一 profile 启动 → 首次会话持久化
- 后果：`Table 'ai_session' doesn't exist` → `GET/POST chat-session` 500；E2E/新人 onboarding 断链
- 最小修法：三处 `spring.session.repository.jdbc` → `spring.ai.session.repository.jdbc`（前缀与 `application.yml:54-60` 一致），各 +8 缩进无需变
- 定级 P1（生产默认 `never` 正确、不污染数据，故非 P0）

### P2-1 降级提示语不贴切
- 现状：「不能修改管理员的角色」（`UserService.java:113`）；把 USER 提成 ADMIN 后再降回 USER 也命中同一句，语义指向不清
- 建议改为「不能降级管理员」或「不能取消管理员角色」
- 影响测试：`UserServiceRoleGuardTest:70`（`hasMessageContaining("不能修改管理员的角色")`）需同步改。属已提交代码的行为变更，**应单独一轮改，不夹在验证里**

### P2-2 默认 profile 缺 `application-local.yml` 时起不来
- `spring.profiles.default: local`，而 `application-local.yml` 被 gitignore；缺该文件时 `app.auth.jwt-secret`/`token-ttl` 无默认值 → 启动失败
- 既有问题，非 S43 引入；本次第 3 项用不存在的 `prodlike` profile + 显式参数绕过

### P2-3 断连单测只覆盖 handler 直接调用
- `GlobalExceptionHandlerDisconnectTest` 断言 handler 返回 void，但未覆盖 Tomcat 真实 `onError` 路径；真实路径由我的浏览器实测覆盖。建议后续补 MockMvc/嵌入式容器级断言

---

## 5. 未覆盖项
- 未做 `updateStatus`/`delete` 的变异验证（仅接口实测拦截）。
- `local` profile 未单独起（缺 `application-local.yml` 因 P2-2），其前缀问题与 e2e 同源、代码同形，按同一缺陷计。
- 未重跑 S45/S46 相关链路。

## 6. 清理证据
- 端口 8092/8012/8088/5173/8010/8091/8011 全部无监听；8092 java 与 8012 vite 进程已终止。
- DROP：`spring_ai_rag_agent_manage_s43_ddl_default`、`_s43_ddl_e2e`、`_s43_fresh`、`_s43_p1`、`_s43_noai`；剩余仅 `_s43`（保留复验）。
- 线上库复核：`flyway(count,max)=(7,'7')`、12 表、645 片段。
- Milvus 容器（etcd/minio/standalone）由我启动，目前 healthy 保持运行，供后续开发；未写入共享 `kb_chunks*`。
- worktree `git status`：仅新增 `spring-ai-rag-agent-manage-ui/e2e/s43-disconnect.mjs`（本次实测脚本）；无其他改动、无 commit。

## 7. 主仓污染处置（组长点名）
- 已停手：不再对主仓做任何写入。本次唯一触及主仓物件是变异期间误落的两处（`UserService.java` 00:26:41 / 00:32:22）—— 起因是我在 worktree 做变异/还原时，有一步用了主仓绝对路径做备份还原；非脚本全局指向主仓。
- 现状核查：主仓 `UserService.java` SHA256 `8B8F8ADA…B73F928`，与 wt-s43 及 `a8c5c36` 版本 `git diff` 为空、逐字节一致；`UserServiceRoleGuardTest.java` 已由组长还原，我未再改。
- 主仓其余 M 项（`pom.xml`、`application*.yml`、`config/`、`chat/` 等）均为开发 S47 改动，未触碰。

## 8. 组长复核意见（2026-12-22 00:50，用户已睡，组长全权处置）

**总体：报告收下，质量合格。1 项 P1 成立，处置权收回组长。**

- **P1（session 前缀）成立，我独立复核过**：`javap -v` 解 `spring-ai-autoconfigure-model-session-jdbc-2.1.0.jar`，
  `JdbcSessionRepositoryProperties` 的 `@ConfigurationProperties` 常量确为 `spring.ai.session.repository.jdbc`，
  三个 profile 写的 `spring.session.repository.jdbc` 绑不上。**归因修正**：这三处死配置是本轮 S43 新写的
  （注释即 "S43："），而 S43 同时把默认值从 `always` 改成 `never` —— 所以是**本轮引入的回归**，不是历史遗留。
  处置：已派给开发，在 S47 同一批次内修完再一起提交；`a8c5c36` 尚未推送，无线上影响。
- **P2-1（降级提示语）接受现状，不改**。`400 + "不能修改管理员的角色"` 语义可接受；为一句文案改动已提交代码
  + 断言，收益不抵风险。记入 S44 备选，不做。
- **P2-2（默认 profile 缺 `application-local.yml` 起不来）**：既有问题，与 S43 无关，记入 S44 工程债。
- **P2-3（断连单测仅覆盖 handler 直调）**：记入 S44，视时间补 MockMvc 级断言。
- **变异验证证据收下**：两道门 `if(false)` → 2 红（`changingOwnRoleRejected`、`demotingAdminRejected`），
  还原后 4/4 绿；`GlobalExceptionHandler` 剔方法 → 复现 `AsyncRequestNotUsableException` + `No converter` 双 ERROR。
  这是本轮最有价值的部分，证明测试不是摆设。
- **主仓污染**：我先后两次 `git checkout` 还原（00:32 的 `UserService.java`、00:34 的 `UserServiceRoleGuardTest.java`），
  最终主仓对 S43 相关文件 `git diff` 为空。已要求测试停手。
- **未覆盖项**接受，不追：`updateStatus`/`delete` 变异、`local` 独立起、S45/S46 链路复跑 —— 都留给 S46 全量回归。
- **`spring-ai-rag-agent-manage-ui/e2e/s43-disconnect.mjs` 不入库**：端口硬编码 8012、与现有 Playwright spec 风格不一致；
  保留在 worktree 作为一次性证据。本报告第 6 节 line 167 的引用保留，读者以本条为准。

**S43 结案口径**：四项修复本身**全部通过**（真机 + 变异双层验证），但**因为 P1 回归，S43 不单独算收口**——
随 S47 批次一起修完前缀、跑一次 `e2e` profile 新库起服务 + `chat-session` 200，再统一提交。
