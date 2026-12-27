package com.example.ragagent.manage.admin.chat;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.session.SessionService;
import org.springframework.ai.session.advisor.SessionAdvisors;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;

import com.example.ragagent.manage.admin.chat.dto.ChatAnswer;
import com.example.ragagent.manage.admin.common.BizException;
import com.example.ragagent.manage.admin.knowledge.KnowledgeBaseMapper;
import com.example.ragagent.manage.admin.knowledge.QaConfigService;
import com.example.ragagent.manage.admin.recall.RecallService;
import com.example.ragagent.manage.admin.recall.dto.RecallResult;

import reactor.core.Disposable;
import reactor.core.publisher.Flux;

/**
 * RAG 问答编排（排期 M4 #2 #4；技术报告 §3.10；功能设计 4.6）。
 *
 * <pre>
 * ① 库级权限校验（未授权 403 / 库被删 404）
 * ② 召回：只针对当前问题，每轮恰好一次（历史问题不重复召回，省计算控上下文）
 * ③ hits 空 → 拒答分支：固定话术，**不调用模型**（日志为证），问题与话术仍落会话历史
 * ④ 组装：库系统提示词 + 编号分段资料 + [Session 顾问注入的压缩后历史] + 当前问题
 * ⑤ ChatClient → 当前 provider 模型（默认 DeepSeek；LLM_PROVIDER 可切 Ollama）
 * ⑥ 引用解析 [n] → 分段元数据；引用开关关则剥离（文本编号保留）
 * ⑦ Session 顾问自动落本轮消息；达到阈值异步压缩（不阻塞当轮）
 * </pre>
 *
 * <p>异常语义（A4.18）：模型不可达/超时 → 502 友好错误，非白屏堆栈。</p>
 */
@Service
public class ChatService {

    private static final Logger log = LoggerFactory.getLogger(ChatService.class);

    /** 拒答固定话术（功能设计 4.6；前端拒答气泡）。 */
    public static final String REFUSAL_ANSWER = "知识库中未找到相关内容。";

    /** 答案中的引用标记 [n]。 */
    private static final Pattern CITATION_PATTERN = Pattern.compile("\\[(\\d{1,2})]");

    private final RecallService recallService;
    private final QaConfigService qaConfigService;
    private final ChatSessionService chatSessionService;
    private final ChatClientProvider chatClientProvider;
    private final SessionService sessionService;
    private final KnowledgeBaseMapper kbMapper;
    private final JdbcTemplate jdbc;
    private final QaUsageService qaUsageService;
    private final com.example.ragagent.manage.admin.eval.QaTraceService qaTraceService;
    private final com.example.ragagent.manage.admin.table.agent.ToolAgentService toolAgentService;

    public ChatService(RecallService recallService, QaConfigService qaConfigService,
                       ChatSessionService chatSessionService, ChatClientProvider chatClientProvider,
                       SessionService sessionService, KnowledgeBaseMapper kbMapper, JdbcTemplate jdbc,
                       QaUsageService qaUsageService,
                       com.example.ragagent.manage.admin.eval.QaTraceService qaTraceService,
                       com.example.ragagent.manage.admin.table.agent.ToolAgentService toolAgentService) {
        this.recallService = recallService;
        this.qaConfigService = qaConfigService;
        this.chatSessionService = chatSessionService;
        this.chatClientProvider = chatClientProvider;
        this.sessionService = sessionService;
        this.kbMapper = kbMapper;
        this.jdbc = jdbc;
        this.qaUsageService = qaUsageService;
        this.qaTraceService = qaTraceService;
        this.toolAgentService = toolAgentService;
    }

    /**
     * 提问（服务端自动带历史并压缩；多轮上下文由 Session 顾问注入）。
     */
    public ChatAnswer ask(Long kbId, String question) {
        long startMs = System.currentTimeMillis();
        Long uid = requireVisible(kbId);
        if (question == null || question.isBlank()) {
            throw new BizException(400, "请输入问题");
        }
        String q = question.strip();
        QaConfigService.Full cfg = qaConfigService.effectiveFull(kbId);

        // ⓪ 会话（P1.1-S15 F4）：先 ensureSession，把真实 sessionId 传进召回写 trace
        String sessionId = chatSessionService.ensureSession(uid, kbId);

        // ① 召回（只针对当前问题；每轮恰好一次——A4.14 日志取证点）
        RecallResult recall = recallService.recall(kbId, q, cfg.topN(), cfg.threshold(), sessionId);
        List<RecallResult.Hit> hits = recall.hits();
        log.info("问答召回 kbId={} sessionId={} hits={} topN={} threshold={}",
                kbId, sessionId, hits.size(), cfg.topN(), cfg.threshold());

        // ② 拒答分支：无分段过阈值 → 固定话术，不调用模型（日志为证，A4.5）；
        //    问题与话术仍写入会话历史，保证多轮上下文与刷新回显完整
        if (hits.isEmpty()) {
            log.info("拒答分支：无分段过阈值，不调用模型 kbId={} sessionId={}", kbId, sessionId);
            sessionService.appendMessage(sessionId, new UserMessage(q));
            sessionService.appendMessage(sessionId, new AssistantMessage(REFUSAL_ANSWER));
            return new ChatAnswer(REFUSAL_ANSWER, List.of(), true, sessionId, recall.traceId());
        }

        // ③ 组装提示（编号资料注入；模型只复述编号——R4 预案在 M4 验收实测）
        // M4-002 修复：参考资料拼进 **system 消息**（拒答无 system 落库，且
        // allow-system-messages=false 不写入会话历史），用户消息只保留提问原文——
        // 刷新回显时 SessionMemoryAdvisor 存的 user 事件即干净问题，气泡不再出现注入全文
        String systemContent = systemPromptFor(cfg.systemPrompt(), recall);
        ChatClientResponse response;
        try {
            response = callModelResponse(sessionId, systemContent, q);
        } catch (Exception e) {
            // A4.18：模型不可达（断网/Key 错误/超时/本地未启动）→ 友好错误，透传日志备查
            log.error("问答模型调用失败 kbId={} sessionId={} reason={}", kbId, sessionId, e.getMessage());
            throw new BizException(502, "对话模型暂时不可用，请稍后重试");
        }
        String answer = extractText(response);
        String rawAnswer = answer == null ? "" : answer;
        // P1.2-S42 生成层拒答：模型只输出 RareToken 时映射为标准话术（trim 后全等，非 contains）
        boolean generatedRefusal = RefusalSignal.isRefusal(rawAnswer);
        String safeAnswer = generatedRefusal ? REFUSAL_ANSWER : RefusalSignal.sanitize(rawAnswer);
        log.info("问答完成 kbId={} sessionId={} 答案长度={} 引用开关={} 生成层拒答={}",
                kbId, sessionId, safeAnswer.length(), cfg.citationEnabled(), generatedRefusal);

        // ④ 引用抽取（开关关 → 空列表；答案文本中的编号标记保留）；生成层拒答不保留引用
        List<ChatAnswer.Citation> citations = !generatedRefusal && cfg.citationEnabled()
                ? extractCitations(safeAnswer, hits, recall.contextEnabled())
                : List.of();
        // ⑤ token 用量记录（G11b；非流式同样记一条）
        QaUsageService.UsageRecord usageRecord = recordUsage(uid, kbId, sessionId,
                qaUsageService.extract(response), safeAnswer,
                System.currentTimeMillis() - startMs, false);
        attachUsage(recall, usageRecord);
        if (generatedRefusal) {
            log.info("生成层拒答：资料不足，返回固定话术 kbId={} sessionId={}", kbId, sessionId);
        }
        return new ChatAnswer(safeAnswer, citations, generatedRefusal, sessionId, recall.traceId());
    }

    /**
     * 流式提问（P1.1 G8a）。事件序列：meta → delta* → done（或 error）。
     *
     * <ul>
     *   <li>校验/召回/拒答判定在流开始前同步完成（异常直接抛给全局异常处理）；</li>
     *   <li>拒答（hits 空）：写会话历史后直接发 meta(refusal=true)+delta(固定话术)+done，不调模型；</li>
     *   <li>LLM 路径：Session 顾问链在 stream 路径照常落库（不手工 appendMessage，避免重复）；</li>
     *   <li>客户端断开：sink.onCancel 注册的回调 dispose 上游订阅并记录已收到部分的用量（partial=1）。</li>
     * </ul>
     */
    public void streamAsk(Long kbId, String question, ChatStreamSink sink) {
        long startMs = System.currentTimeMillis();
        Long uid = requireVisible(kbId);
        if (question == null || question.isBlank()) {
            throw new BizException(400, "请输入问题");
        }
        String q = question.strip();
        QaConfigService.Full cfg = qaConfigService.effectiveFull(kbId);

        // F4：先 ensureSession 再召回，把真实 sessionId 写入 trace（流式同样）
        String sessionId = chatSessionService.ensureSession(uid, kbId);
        // B5：默认关时 tryHandle 首行 null → 原 RAG 路径；handled 时 recall 为 TOOL trace（hits 空）
        com.example.ragagent.manage.admin.table.agent.ToolAgentService.Plan toolPlan =
                toolAgentService == null ? null
                        : toolAgentService.tryHandle(kbId, uid, q, sessionId);
        boolean toolMode = toolPlan != null;
        RecallResult recall = toolMode ? toolPlan.recall()
                : recallService.recall(kbId, q, cfg.topN(), cfg.threshold(), sessionId);
        List<RecallResult.Hit> hits = recall.hits();
        log.info("流式问答召回 kbId={} sessionId={} hits={} topN={} threshold={} mode={}",
                kbId, sessionId, hits.size(), cfg.topN(), cfg.threshold(),
                toolMode ? "TOOL" : "RAG");

        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("sessionId", sessionId);
        meta.put("traceId", recall.traceId());
        meta.put("citations", List.of());
        meta.put("refusal", !toolMode && hits.isEmpty());
        if (toolMode) {
            meta.put("toolAgent", toolPlan.toolAgentMeta());
        }

        if (!toolMode && hits.isEmpty()) {
            log.info("拒答分支：无分段过阈值，不调用模型 kbId={} sessionId={}", kbId, sessionId);
            sessionService.appendMessage(sessionId, new UserMessage(q));
            sessionService.appendMessage(sessionId, new AssistantMessage(REFUSAL_ANSWER));
            sink.send("meta", meta);
            sink.send("delta", Map.of("content", REFUSAL_ANSWER));
            Map<String, Object> done = new LinkedHashMap<>();
            done.put("citations", List.of());
            done.put("refusal", true);
            done.put("traceId", recall.traceId());
            done.put("messageKey", chatSessionService.lastAssistantMessageKey(sessionId));
            done.put("usage", null);
            sink.send("done", done);
            sink.complete();
            return;
        }

        String systemContent = toolMode
                ? (cfg.systemPrompt() == null ? "" : cfg.systemPrompt()) + "\n\n"
                        + toolPlan.systemContent() + "\n\n" + RefusalSignal.INSTRUCTION
                : systemPromptFor(cfg.systemPrompt(), recall);
        sink.send("meta", meta);

        StringBuilder answer = new StringBuilder();
        AtomicReference<QaUsageService.UsageSnapshot> usageRef = new AtomicReference<>();
        AtomicBoolean terminal = new AtomicBoolean(false);
        AtomicBoolean recorded = new AtomicBoolean(false);
        // P1.2-S42 流式生成层拒答：undecided 时缓冲开头，判定为 token 后不再向前端发原文
        AtomicReference<String> answerMode = new AtomicReference<>("undecided");
        // normal 模式已发送的原始字符数（按 answer 累计文本计；用于“按需缓冲”增量下发）
        java.util.concurrent.atomic.AtomicInteger sentRaw = new java.util.concurrent.atomic.AtomicInteger(0);
        Disposable[] subscription = new Disposable[1];

        Runnable cancelHandler = () -> {
            if (terminal.compareAndSet(false, true)) {
                if (subscription[0] != null) {
                    subscription[0].dispose();
                }
                log.info("流式问答客户端断开，取消上游订阅 kbId={} sessionId={}", kbId, sessionId);
                // S42：取消也要把余量发出去（send 失败由 sink 自行吞掉；半截 token 前缀丢弃）
                if ("normal".equals(answerMode.get())) {
                    flushRest(answer.toString(), sentRaw, sink);
                }
                // S44：只落“实际发出去”的前缀；未发的缓冲（拒答门 undecided/refusal）
                // 一律不入库——取消动作不能绕过生成层拒答门。
                int sent = Math.min(sentRaw.get(), answer.length());
                String shown = answer.substring(0, sent);
                String stoppedContent = shown.isBlank()
                        ? "（已停止）" : shown + "\n\n（已停止）";
                // P3 #3 职责边界：这里刻意不发 sink.send("done")——SseChatStreamSink.send 在
                // finished||cancelled 时直接 return，而 cancelIfUnfinished() 先置 cancelled=true
                // 再回调本 handler，此处发 done 是 no-op；收尾由前端 AbortError 分支 +
                // 已落库的“（已停止）”承担。
                try {
                    sessionService.appendMessage(sessionId, new AssistantMessage(stoppedContent));
                } catch (Exception e) {
                    log.warn("取消时落已停止消息失败 kbId={} sessionId={} reason={}",
                            kbId, sessionId, e.getMessage());
                }
                attachUsage(recall, recordUsage(uid, kbId, sessionId, usageRef.get(),
                        answer.toString(), System.currentTimeMillis() - startMs, true, recorded, toolPlan));
            }
        };
        sink.onCancel(cancelHandler);
        if (terminal.get()) {
            // onCancel 时 sink 已处于断开状态（回调已执行）
            return;
        }

        try {
            Flux<ChatClientResponse> flux = callModelStream(sessionId, systemContent, q);
            subscription[0] = flux.subscribe(
                    resp -> {
                        if (terminal.get()) {
                            return;
                        }
                        QaUsageService.UsageSnapshot snap = qaUsageService.extract(resp);
                        if (snap != null) {
                            usageRef.set(snap);
                        }
                        String delta = extractText(resp);
                        if (delta == null || delta.isEmpty()) {
                            return;
                        }
                        answer.append(delta);
                        String mode = answerMode.get();
                        if ("refusal".equals(mode)) {
                            return; // 已判定为拒答：不再向前端输出模型原文
                        }
                        String sofar = answer.toString();
                        if ("normal".equals(mode)) {
                            emitNormalSuffix(sofar, sentRaw, sink);
                            return;
                        }
                        // undecided：开头可能是 token 前缀，也可能直接是标准话术 → 先缓冲
                        String trimmed = sofar.trim();
                        boolean tokenPrefix = trimmed.length() < RefusalSignal.TOKEN.length()
                                && RefusalSignal.TOKEN.startsWith(trimmed);
                        boolean phrasePrefix = trimmed.length() < REFUSAL_ANSWER.length()
                                && REFUSAL_ANSWER.startsWith(trimmed);
                        if (tokenPrefix || phrasePrefix) {
                            return; // 继续缓冲
                        }
                        if (RefusalSignal.isRefusal(sofar)) {
                            answerMode.set("refusal");
                            return;
                        }
                        answerMode.set("normal");
                        emitNormalSuffix(sofar, sentRaw, sink);
                    },
                    err -> {
                        if (terminal.compareAndSet(false, true)) {
                            log.error("流式问答模型调用失败 kbId={} sessionId={} reason={}",
                                    kbId, sessionId, err.getMessage());
                            attachUsage(recall, recordUsage(uid, kbId, sessionId, usageRef.get(),
                                    answer.toString(), System.currentTimeMillis() - startMs, true, recorded, toolPlan));
                            sink.error(502, "对话模型暂时不可用，请稍后重试");
                        }
                    },
                    () -> {
                        if (terminal.compareAndSet(false, true)) {
                            boolean generatedRefusal = RefusalSignal.isRefusal(answer.toString());
                            String safeAnswer = generatedRefusal ? REFUSAL_ANSWER
                                    : RefusalSignal.sanitize(answer.toString());
                            List<ChatAnswer.Citation> citations = !generatedRefusal && cfg.citationEnabled()
                                    ? extractCitations(safeAnswer, hits, recall.contextEnabled())
                                    : List.of();
                            QaUsageService.UsageSnapshot snap = usageRef.get();
                            QaUsageService.UsageRecord usageRecord = recordUsage(uid, kbId, sessionId,
                                    snap, safeAnswer, System.currentTimeMillis() - startMs, false, recorded, toolPlan);
                            attachUsage(recall, usageRecord);
                            QaUsageService.Cost cost = usageRecord == null ? null : usageRecord.cost();
                            log.info("流式问答完成 kbId={} sessionId={} 答案长度={} 生成层拒答={}",
                                    kbId, sessionId, safeAnswer.length(), generatedRefusal);
                            if (generatedRefusal) {
                                // 缓冲期未向前端发过任何 delta；补发一次标准话术
                                sink.send("delta", Map.of("content", REFUSAL_ANSWER));
                            } else if ("normal".equals(answerMode.get())) {
                                // 流结束：余量无条件下发（只丢弃半截 token 前缀）
                                flushRest(answer.toString(), sentRaw, sink);
                            } else if ("undecided".equals(answerMode.get()) && !safeAnswer.isEmpty()) {
                                // 修复（S42 复核）：undecided 只缓冲未发送时（模型只输出
                                // “知识库中未找到相关内容”少了句号 → 非全等、非 token），
                                // 流结束必须把缓冲内容补发，否则前端是空气泡。
                                sink.send("delta", Map.of("content", safeAnswer));
                            }

                            Map<String, Object> done = new LinkedHashMap<>();
                            done.put("citations", citations);
                            done.put("refusal", generatedRefusal);
                            done.put("traceId", recall.traceId());
                            if (toolMode) {
                                done.put("toolAgent", toolPlan.toolAgentMeta());
                            }
                            done.put("messageKey", chatSessionService.lastAssistantMessageKey(sessionId));
                            done.put("usage", usageSummary(snap, cost));
                            sink.send("done", done);
                            sink.complete();
                        }
                    });
            if (terminal.get() && subscription[0] != null) {
                subscription[0].dispose();
            }
        } catch (Exception e) {
            if (terminal.compareAndSet(false, true)) {
                log.error("流式问答启动失败 kbId={} sessionId={} reason={}", kbId, sessionId, e.getMessage());
                sink.error(502, "对话模型暂时不可用，请稍后重试");
            }
        }
    }

    /**
     * 单轮模型调用（Session 顾问链：注入压缩后历史 → 调模型 → 落本轮消息 → 超限异步压缩）。
     * protected 供单测覆写（隔离真实模型依赖）；生产实现仅此一处。
     */
    protected ChatClientResponse callModelResponse(String sessionId, String systemPrompt, String userContent) {
        return chatClientProvider.chatClient().prompt()
                .advisors(chatClientProvider.sessionAdvisors())
                .advisors(SessionAdvisors.session(sessionId))
                .system(systemPrompt)
                .user(userContent)
                .call()
                .chatClientResponse();
    }

    /**
     * 流式模型调用（Session 顾问链的 adviseStream 路径：历史注入/本轮落库/压缩照常）。
     * protected 供单测覆写。
     */
    protected Flux<ChatClientResponse> callModelStream(String sessionId, String systemPrompt, String userContent) {
        return chatClientProvider.chatClient().prompt()
                .advisors(chatClientProvider.sessionAdvisors())
                .advisors(SessionAdvisors.session(sessionId))
                .system(systemPrompt)
                .user(userContent)
                .stream()
                .chatClientResponse();
    }

    /** 从 ChatClientResponse 抽出增量文本（无结果/无文本返回空串）。 */
    private String extractText(ChatClientResponse response) {
        if (response == null || response.chatResponse() == null) {
            return "";
        }
        ChatResponse cr = response.chatResponse();
        if (cr.getResult() == null || cr.getResult().getOutput() == null) {
            return "";
        }
        String text = cr.getResult().getOutput().getText();
        return text == null ? "" : text;
    }

    /** 记录用量（只写一次；失败不影响问答）。partial 时若无最终 usage 则按已收到文本估算 output。 */
    private QaUsageService.UsageRecord recordUsage(Long uid, Long kbId, String sessionId,
                                                   QaUsageService.UsageSnapshot snap, String answer,
                                                   long latencyMs, boolean partial) {
        return recordUsage(uid, kbId, sessionId, snap, answer, latencyMs, partial, new AtomicBoolean(false));
    }

    /** G11a：把 qa_usage.id 回填到本次问答的 trace（尽力而为，失败不影响问答）。 */
    private void attachUsage(RecallResult recall, QaUsageService.UsageRecord record) {
        if (recall == null || record == null) {
            return;
        }
        qaTraceService.attachUsage(recall.traceId(), record.id());
    }

    private QaUsageService.UsageRecord recordUsage(Long uid, Long kbId, String sessionId,
                                            QaUsageService.UsageSnapshot snap, String answer,
                                            long latencyMs, boolean partial, AtomicBoolean recorded) {
        return recordUsage(uid, kbId, sessionId, snap, answer, latencyMs, partial, recorded, null);
    }

    /** B5：工具路径把 Stage1 usage 与 Stage2 逐项合并（各自 phase 计价），缺失不虚增。 */
    private QaUsageService.UsageRecord recordUsage(Long uid, Long kbId, String sessionId,
                                            QaUsageService.UsageSnapshot snap, String answer,
                                            long latencyMs, boolean partial, AtomicBoolean recorded,
                                            com.example.ragagent.manage.admin.table.agent.ToolAgentService.Plan plan) {
        if (qaUsageService == null || !recorded.compareAndSet(false, true)) {
            return null;
        }
        QaUsageService.UsageSnapshot effective = snap;
        // 为什么不是 `snap == null`：流中会先到 usage=0/0/0 的非 null 帧；
        // 取消时该帧正是 usageRef 的值，必须按“无有效 completion”估算，否则取消流恒记 0。
        if (partial && (effective == null || effective.completionTokens() == 0)) {
            int est = estimateTokens(answer);
            effective = new QaUsageService.UsageSnapshot(0, est, est, 0, 0, null);
        }
        if (plan != null) {
            return qaUsageService.recordMergedWithId(kbId, sessionId, uid, plan.stage1Usage(),
                    plan.stage1Utc(), effective, latencyMs, partial, QaUsageService.utcNow());
        }
        return qaUsageService.recordWithId(kbId, sessionId, uid, effective, latencyMs, partial,
                QaUsageService.utcNow());
    }

    private static int estimateTokens(String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        // 中文约 1 字 ≈ 1–1.5 token；保守按 1.5 字/token 估算（仅中断且无 usage 时兜底）
        return Math.max(1, (int) Math.ceil(text.length() / 1.5));
    }

    private Map<String, Object> usageSummary(QaUsageService.UsageSnapshot snap, QaUsageService.Cost cost) {
        if (snap == null && cost == null) {
            return null;
        }
        Map<String, Object> m = new LinkedHashMap<>();
        if (snap != null) {
            m.put("model", snap.model());
            // 计数字段用 int（全局 Jackson 把 Long 序列化为字符串，M2-007 教训）
            m.put("promptTokens", (int) Math.min(snap.promptTokens(), Integer.MAX_VALUE));
            m.put("completionTokens", (int) Math.min(snap.completionTokens(), Integer.MAX_VALUE));
            m.put("totalTokens", (int) Math.min(snap.totalTokens(), Integer.MAX_VALUE));
            m.put("cacheReadTokens", (int) Math.min(snap.cacheReadTokens(), Integer.MAX_VALUE));
            m.put("cacheWriteTokens", (int) Math.min(snap.cacheWriteTokens(), Integer.MAX_VALUE));
        }
        if (cost != null) {
            m.put("costUsd", cost.costUsd());
            m.put("pricingPhase", cost.phase());
        }
        return m;
    }

    /** normal 模式按需缓冲：只压住“尚未收全的 token 前缀”，其余整段立即下发。 */
    private static void emitNormalSuffix(String acc, java.util.concurrent.atomic.AtomicInteger sentRaw,
                                         ChatStreamSink sink) {
        int from = sentRaw.get();
        int safeCut = incompleteTokenPrefixIndex(acc, from);
        if (safeCut <= from) {
            return;
        }
        String chunk = RefusalSignal.sanitize(acc.substring(from, safeCut));
        sentRaw.set(safeCut);
        if (!chunk.isEmpty()) {
            sink.send("delta", Map.of("content", chunk));
        }
    }

    /**
     * 流结束 / 取消：余量**无条件**下发（不丢字）；若余量末尾是半截 token 前缀则丢弃它，
     * 绝不让前端看到 token 碎片。
     */
    private static void flushRest(String acc, java.util.concurrent.atomic.AtomicInteger sentRaw,
                                  ChatStreamSink sink) {
        int from = sentRaw.get();
        if (from >= acc.length()) {
            return;
        }
        String rest = acc.substring(from);
        int cut = incompleteTokenPrefixIndex(rest, 0);
        if (cut >= 0 && cut < rest.length()) {
            rest = rest.substring(0, cut);
        }
        sentRaw.set(acc.length());
        if (!rest.isEmpty()) {
            sink.send("delta", Map.of("content", RefusalSignal.sanitize(rest)));
        }
    }

    /**
     * 返回“未收全的 token 前缀”的起始下标（没有则返回 {@code text.length()}）。
     * 判定用 {@code TOKEN.startsWith(tail)} 且 tail 更短；从 {@code from} 起**正序**扫描——
     * 反向 lastIndexOf 会在 {@code <<} 收全第一个 '<' 时把第一个 '<' 提前放行，造成泄漏。
     */
    private static int incompleteTokenPrefixIndex(String text, int from) {
        int start = Math.max(from, text.length() - RefusalSignal.TOKEN.length() + 1);
        for (int i = start; i < text.length(); i++) {
            if (text.charAt(i) != '<') {
                continue;
            }
            String tail = text.substring(i);
            if (tail.length() < RefusalSignal.TOKEN.length() && RefusalSignal.TOKEN.startsWith(tail)) {
                return i;
            }
        }
        return text.length();
    }

    /**
     * 系统提示词 + 编号资料块（[n] 与本次召回排名一一对应，供答案引用）。
     * 资料放 system 而非 user：避免注入块被 Session 顾问当作"用户消息"落库（M4-002）。
     */
    /**
     * 从一次 recall 结果组装系统提示（唯一取 flag 的地方）：{@code contextEnabled} 只从
     * {@link RecallResult#contextEnabled()} 读，caller 不得自己推断 —— 这样测试可以通过
     * 本方法覆盖「调用点是否把开关传下去」，避免「恒 true」这类回归悄悄通过。
     */
    static String systemPromptFor(String kbSystemPrompt, RecallResult recall) {
        return buildSystemPrompt(kbSystemPrompt, recall.hits(), recall.contextEnabled());
    }

    static String buildSystemPrompt(String kbSystemPrompt, List<RecallResult.Hit> hits,
                                    boolean contextEnabled) {
        StringBuilder sb = new StringBuilder(kbSystemPrompt);
        sb.append("\n\n以下是从知识库检索到的参考资料（已自动编号）：\n\n");
        for (RecallResult.Hit h : hits) {
            sb.append("[").append(h.rank()).append("] 来源：").append(h.filename())
                    .append(" 分段#").append(h.chunkSeq());
            // P1-1：context 关闭时不输出位置标签，保证 prompt 与 A 版本逐字符相同
            if (contextEnabled && h.sourceRef() != null && !h.sourceRef().isBlank()) {
                sb.append(" 位置：").append(h.sourceRef());
            }
            sb.append("\n").append(contextEnabled && h.contextText() != null
                    ? h.contextText() : h.content()).append("\n\n");
        }
        sb.append("仅依据以上资料回答，并在关键结论后使用 [编号] 标注引用出处；")
                .append("资料不足以回答时直接说明。");
        // P1.2-S42：生成层拒答指令（先核对资料，再决定是否输出 RareToken）
        sb.append(RefusalSignal.INSTRUCTION);
        return sb.toString();
    }

    /** 从答案中抽取 [n] 引用（去重、保序、越界丢弃），映射到本次召回分段。 */
    private List<ChatAnswer.Citation> extractCitations(String answer, List<RecallResult.Hit> hits,
                                                       boolean contextEnabled) {
        Set<Integer> ranks = new LinkedHashSet<>();
        Matcher m = CITATION_PATTERN.matcher(answer);
        while (m.find()) {
            int rank = Integer.parseInt(m.group(1));
            if (rank >= 1 && rank <= hits.size()) {
                ranks.add(rank);
            }
        }
        List<ChatAnswer.Citation> out = new ArrayList<>(ranks.size());
        for (Integer rank : ranks) {
            RecallResult.Hit h = hits.get(rank - 1);
            String citationText = contextEnabled && h.contextText() != null
                    ? h.contextText() : h.content();
            // P2-3：引用回指 central hit 的来源位置与上下文 seq 范围
            out.add(new ChatAnswer.Citation(rank, h.docId(), h.filename(),
                    h.chunkId(), h.chunkSeq(), citationText,
                    CitationHighlighter.highlights(answer, citationText, rank),
                    contextEnabled ? h.sourceRef() : null,
                    contextEnabled ? h.contextSeqFrom() : null,
                    contextEnabled ? h.contextSeqTo() : null));
        }
        return out;
    }

    /** 可见性（管理员短路，否则须有授权；库不存在 → 404 供前端"库已被删除"提示）。 */
    private Long requireVisible(Long kbId) {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        Long uid = auth == null ? null : (Long) auth.getPrincipal();
        if (kbMapper.selectById(kbId) == null) {
            throw new BizException(404, "知识库不存在");
        }
        boolean isAdmin = auth != null && auth.getAuthorities().stream()
                .anyMatch(a -> "ROLE_ADMIN".equals(a.getAuthority()));
        if (isAdmin) {
            return uid;
        }
        Integer n = jdbc.queryForObject(
                "SELECT COUNT(*) FROM kb_authorization WHERE kb_id = ? AND user_id = ?",
                Integer.class, kbId, uid);
        if (n == null || n == 0) {
            throw new BizException(403, "无权限");
        }
        return uid;
    }
}