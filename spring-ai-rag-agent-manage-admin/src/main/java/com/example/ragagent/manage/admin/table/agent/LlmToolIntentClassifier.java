package com.example.ragagent.manage.admin.table.agent;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import com.example.ragagent.manage.admin.common.LogSafe;
import com.example.ragagent.manage.admin.table.tool.TableToolProperties;
import com.example.ragagent.manage.admin.table.tool.ToolIntentClassifier;
import com.example.ragagent.manage.admin.table.TableSearchService.ColumnSummary;
import com.example.ragagent.manage.admin.table.TableSearchService.TableHit;

/**
 * 意图 LLM 分类器（设计 §5.1 第 7 步）：只会在弱规则 + probe 未决时被调用一次。
 *
 * <p>默认关（{@code app.tool-agent.intent-llm.enabled=false}）；只看候选表的 caption/列名（≤5 表、
 * 每表 ≤20 列），**不含任何行值**；超时 1.5s（可配）；只接受单 token `TABLE` / `NOT_TABLE`，
 * 其它/异常/超时 → `UNCERTAIN`（门回退 RAG）。</p>
 */
@Component
public class LlmToolIntentClassifier implements ToolIntentClassifier {

    private static final Logger log = LoggerFactory.getLogger(LlmToolIntentClassifier.class);

    static final String SYSTEM = """
            你只是表格问答的路由器。给定用户问题与候选表的标题/列名（无行数据），判断问题是否需要查表。
            只输出一个词：问题需要读取表格数据时输出 TABLE；否则输出 NOT_TABLE。不要输出解释。
            """;

    private final TableToolProperties props;
    private final ObjectProvider<ChatModel> chatModel;
    private final String provider;
    private final org.springframework.core.task.AsyncTaskExecutor intentLlmExecutor;

    public LlmToolIntentClassifier(TableToolProperties props,
                                   ObjectProvider<ChatModel> chatModel,
                                   @org.springframework.beans.factory.annotation.Value(
                                           "${app.llm.provider:deepseek}") String provider,
                                   @org.springframework.beans.factory.annotation.Qualifier("intentLlmExecutor")
                                   org.springframework.core.task.AsyncTaskExecutor intentLlmExecutor) {
        this.props = props;
        this.chatModel = chatModel;
        this.provider = provider == null ? "deepseek"
                : provider.trim().toLowerCase(java.util.Locale.ROOT);
        this.intentLlmExecutor = intentLlmExecutor;
    }

    @Override
    public boolean isEnabled() {
        return props.getIntentLlm().isEnabled() && chatModel.getIfAvailable() != null;
    }

    @Override
    public Verdict classify(String question, List<TableHit> candidates) {
        if (!isEnabled() || question == null || question.isBlank()) {
            return Verdict.UNCERTAIN;
        }
        ChatModel model = chatModel.getIfAvailable();
        if (model == null) {
            return Verdict.UNCERTAIN;
        }
        long timeoutMs = Math.max(1L, props.getIntentLlm().getTimeoutMs());
        Long budgetTimeout = com.example.ragagent.manage.admin.table.tool.ToolBudgetContext
                .callTimeoutMsOrNull();
        com.example.ragagent.manage.admin.table.tool.ToolBudget budget =
                com.example.ragagent.manage.admin.table.tool.ToolBudgetContext.currentBudget();
        if (budgetTimeout != null) {
            if (budgetTimeout <= 0) {
                return Verdict.UNCERTAIN;   // 预算耗尽：不提交任务
            }
            timeoutMs = Math.min(timeoutMs, budgetTimeout);
        }
        // maxTokens=4 会被 DeepSeek thinking 吃掉（只出推理不出 TABLE）；≥64 且显式关闭 thinking。
        org.springframework.ai.chat.prompt.ChatOptions options = "deepseek".equals(provider)
                ? org.springframework.ai.deepseek.DeepSeekChatOptions.builder()
                        .maxTokens(64).disableThinking().build()
                : ChatOptions.builder().temperature(0.0).maxTokens(64).build();
        Prompt prompt = new Prompt(List.of(new SystemMessage(SYSTEM),
                new UserMessage(userContent(question, candidates))), options);
        final org.springframework.security.core.context.SecurityContext securityContext =
                org.springframework.security.core.context.SecurityContextHolder.getContext();
        java.util.concurrent.Future<ChatResponse> future;
        try {
            // S1：专用单 worker（队列 4）；不占 commonPool，队列满 → UNCERTAIN 回退 RAG
            future = intentLlmExecutor.submit(
                    () -> com.example.ragagent.manage.admin.table.tool.ToolBudgetContext.runWith(
                            budget, () -> {
                                org.springframework.security.core.context.SecurityContext
                                        previous = org.springframework.security.core.context
                                                .SecurityContextHolder.getContext();
                                try {
                                    org.springframework.security.core.context
                                            .SecurityContextHolder.setContext(securityContext);
                                    return model.call(prompt);
                                } finally {
                                    org.springframework.security.core.context
                                            .SecurityContextHolder.setContext(previous);
                                }
                            }));
        } catch (java.util.concurrent.RejectedExecutionException e) {
            log.warn("event=tool_gate phase=intent-llm rule=rejected");
            return Verdict.UNCERTAIN;
        }
        try {
            ChatResponse response = future.get(timeoutMs, TimeUnit.MILLISECONDS);
            return parse(text(response));
        } catch (java.util.concurrent.TimeoutException e) {
            future.cancel(true);
            log.warn("event=tool_gate phase=intent-llm rule=timeout timeoutMs={}", timeoutMs);
            return Verdict.UNCERTAIN;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Verdict.UNCERTAIN;
        } catch (java.util.concurrent.ExecutionException e) {
            log.warn("event=tool_gate phase=intent-llm rule=error reason={}",
                    LogSafe.reason(LogSafe.TOOL_CALL_FAILED, e.getCause()));
            return Verdict.UNCERTAIN;
        }
    }

    /** 候选表只给 caption/列名（最多 maxTables/20 列/每名 64 字），绝不含行值。 */
    static String userContent(String question, List<TableHit> candidates) {
        StringBuilder sb = new StringBuilder();
        sb.append("问题：").append(question.strip()).append('\n');
        sb.append("候选表：\n");
        int tables = 0;
        if (candidates != null) {
            for (TableHit hit : candidates) {
                if (tables++ >= 5) {
                    break;
                }
                sb.append("- 表：").append(truncate(hit.caption(), 64)).append("；列：");
                int columns = 0;
                for (ColumnSummary column : hit.columns()) {
                    if (columns++ >= 20) {
                        break;
                    }
                    if (columns > 1) {
                        sb.append('、');
                    }
                    sb.append(truncate(column.headerText(), 64));
                }
                sb.append('\n');
            }
        }
        return sb.toString();
    }

    static Verdict parse(String text) {
        if (text == null) {
            return Verdict.UNCERTAIN;
        }
        String value = text.strip().toUpperCase(java.util.Locale.ROOT);
        if (value.contains("NOT_TABLE")) {
            return Verdict.NOT_TABLE;
        }
        if (value.equals("TABLE")) {
            return Verdict.TABLE;
        }
        return Verdict.UNCERTAIN;
    }

    private static String text(ChatResponse response) {
        if (response == null || response.getResult() == null
                || response.getResult().getOutput() == null) {
            return null;
        }
        return response.getResult().getOutput().getText();
    }

    private static String truncate(String value, int max) {
        if (value == null) {
            return "";
        }
        return value.length() <= max ? value : value.substring(0, max);
    }
}