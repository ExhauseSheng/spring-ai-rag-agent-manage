package com.example.ragagent.manage.admin.chat;

import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.api.Advisor;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.session.SessionService;
import org.springframework.ai.session.advisor.SessionAdvisors;
import org.springframework.ai.session.compaction.ChatModelSummarizer;
import org.springframework.ai.session.compaction.CompactionResult;
import org.springframework.ai.session.compaction.CompactionStrategy;
import org.springframework.ai.session.compaction.CompactionTrigger;
import org.springframework.ai.session.compaction.CompositeCompactionTrigger;
import org.springframework.ai.session.compaction.TokenCountTrigger;
import org.springframework.ai.session.compaction.TurnCountTrigger;
import org.springframework.ai.session.compaction.WindowCompactionStrategy;
import org.springframework.stereotype.Component;

/**
 * 问答 ChatClient 与 Session 顾问装配（技术报告 §3.7.3；排期 M4 #2 #3）。
 *
 * <p><b>压缩口径（已拍板决策 3：最近 6 条原文 + 旧史 LLM 摘要 + 8K 上限）</b>：
 * <ul>
 *   <li>触发：3 轮（≈6 条消息）或 ≈5500 token（中文 8K 字符 ≈ 5–6K token）；
 *       token 计数用 JTokkit 估算器（starter 默认）</li>
 *   <li>窗口：保留最近 3 轮原文，更早消息由 {@link ChatModelSummarizer} 生成摘要后
 *       以独立消息注入（"会话摘要"），摘要失败自动降级窗口截断（官方内置 rawCut），
 *       问答不受影响——A4.13 降级路径</li>
 *   <li>异步压缩（asyncCompaction=true）：不阻塞当轮回复（A4.11 日志取证点）</li>
 *   <li>存储与 prompt 分离：历史全量事件落库，前端刷新回显完整（§3.7.4）</li>
 * </ul></p>
 *
 * <p>摘要模型注入 @Primary 开关 Bean（{@link ChatModel}）——问答与摘要跟随同一
 * LLM_PROVIDER（技术报告 §3.11 约束 3）。</p>
 */
@Component
public class ChatClientProvider {

    private static final Logger log = LoggerFactory.getLogger(ChatClientProvider.class);

    /** 保留窗口轮数（3 轮 ≈ 6 条原文）。 */
    private static final int WINDOW_TURNS = 3;
    /** 触发压缩的轮数阈值（≈6 条消息）。 */
    private static final int TURN_TRIGGER = 3;
    /** 触发压缩与窗口预算的 token 阈值（≈8K 中文字符）。 */
    private static final int TOKEN_BUDGET = 5500;

    private final ChatClient chatClient;
    private final List<Advisor> sessionAdvisors;

    public ChatClientProvider(ChatModel answerChatModel, SessionService sessionService) {
        this.chatClient = ChatClient.builder(answerChatModel).build();

        CompactionTrigger trigger = CompositeCompactionTrigger.anyOf(
                new TurnCountTrigger(TURN_TRIGGER),
                TokenCountTrigger.builder().threshold(TOKEN_BUDGET).build());
        WindowCompactionStrategy window = WindowCompactionStrategy.builder()
                .lastTurns(WINDOW_TURNS)
                .tokenBudget(TOKEN_BUDGET)
                .summarizer(ChatModelSummarizer.builder(answerChatModel)
                        .systemPrompt("请将以下对话压缩为保留关键事实的摘要，用于延续后续问答的上下文；"
                                + "保留用户目标、已确认结论与未决问题，省略寒暄与重复表述。")
                        .onSummarizationFailure(req -> log.warn(
                                "会话摘要失败，降级为窗口截断（当轮问答不受影响，下轮重试）"))
                        .build())
                .build();
        // M4-003 修复：压缩可观测性——starter 压缩链路仅在 DEBUG 输出"overtaken"类日志，
        // 成功压缩零 INFO 取证（A4.11 要求日志为证）。用策略装饰器补"触发/完成"两条 INFO。
        CompactionStrategy strategy = request -> {
            log.info("会话压缩触发 sessionId={} 当前轮数={} 事件数={}",
                    request.session().id(), request.currentTurnCount(), request.events().size());
            CompactionResult result = window.compact(request);
            log.info("会话压缩完成 sessionId={} 并入摘要事件={} 摘要条数={} 预计节省token={}",
                    request.session().id(), result.coveredEvents().size(),
                    result.summary().size(), result.tokensEstimatedSaved());
            return result;
        };

        this.sessionAdvisors = SessionAdvisors.builder(sessionService)
                .compaction(trigger, strategy)
                .asyncCompaction(true)   // 压缩不阻塞回复（A4.11）
                // S42：生成层拒答的 RareToken 消息不进入/不落会话（避免污染上下文与回显）
                .memory(m -> m.messageFilter(msg ->
                        !(msg instanceof org.springframework.ai.chat.messages.AssistantMessage)
                                || !RefusalSignal.isToken(msg.getText())))
                .build();
        log.info("Session 顾问已装配：窗口={}轮 token预算={} 触发=轮数{}|token{}（异步压缩）",
                WINDOW_TURNS, TOKEN_BUDGET, TURN_TRIGGER, TOKEN_BUDGET);
    }

    /** 问答用 ChatClient（模型 = @Primary 开关 Bean，跟随 LLM_PROVIDER）。 */
    public ChatClient chatClient() {
        return chatClient;
    }

    /** Session 顾问链（历史注入 + 本轮落库 + 超限压缩）。 */
    public List<Advisor> sessionAdvisors() {
        return sessionAdvisors;
    }
}