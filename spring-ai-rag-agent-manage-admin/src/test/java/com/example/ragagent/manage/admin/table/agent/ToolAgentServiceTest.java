package com.example.ragagent.manage.admin.table.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;

import com.example.ragagent.manage.admin.eval.QaTraceService;
import com.example.ragagent.manage.admin.table.tool.GateDecision;
import com.example.ragagent.manage.admin.table.tool.TableToolProperties;
import com.example.ragagent.manage.admin.table.tool.ToolBudget;
import com.example.ragagent.manage.admin.table.tool.ToolContext;
import com.example.ragagent.manage.admin.table.tool.ToolDispatcher;
import com.example.ragagent.manage.admin.table.tool.ToolErrorCode;
import com.example.ragagent.manage.admin.table.tool.ToolIntentGate;
import com.example.ragagent.manage.admin.table.tool.ToolRegistry;
import com.example.ragagent.manage.admin.table.tool.ToolResult;

import reactor.core.publisher.Flux;
import tools.jackson.databind.ObjectMapper;

/**
 * B5 Stage1：独立 client（无 SessionAdvisors）、raw tool_calls（不自执行）、轮次/预算/失败回退、
 * canonical schema 回调、DATA ONLY 结果块。
 */
class ToolAgentServiceTest {

    private final TableToolProperties props = props();
    private final ToolIntentGate gate = mock(ToolIntentGate.class);
    private final ToolDispatcher dispatcher = mock(ToolDispatcher.class);
    private final QaTraceService trace = mock(QaTraceService.class);
    private final ObjectMapper mapper = new ObjectMapper();
    private final ScriptedChatModel model = new ScriptedChatModel();

    private ToolAgentService service() {
        return new ToolAgentService(props, gate, dispatcher, new ToolRegistry(props), model,
                trace, mapper);
    }

    @Test
    void rawToolCallIsDispatchedOnceAndBuildsDataOnlyPlan() {
        when(gate.evaluate(any(), any())).thenReturn(GateDecision.tool("TABLE_COUNT", 0, 0.9,
                List.of(1001L)));
        when(dispatcher.newBudget()).thenReturn(new ToolBudget(4, 8_000, 1_500));
        when(dispatcher.execute(eq("get_table_rows"), any(), any(), any()))
                .thenReturn(ToolResult.ok("get_table_rows",
                        Map.of("rows", List.of(Map.of("values", List.of("张三"))),
                                "returned", 1),
                        new ToolResult.Meta(1, 1, 60, false, 0)));
        when(dispatcher.toJson(eq("get_table_rows"), any()))
                .thenReturn("{\"tool\":\"get_table_rows\",\"ok\":true}");
        when(trace.record(any())).thenReturn(777L);
        model.responses.add(toolCallResponse("get_table_rows",
                "{\"tableId\":\"1001\",\"columns\":[\"姓名\"]}"));
        model.responses.add(textResponse("规划器不该产答案"));

        ToolAgentService.Plan plan = service().tryHandle(1L, 7L, "一年级三班有多少人", "s1");

        assertThat(plan).isNotNull();
        assertThat(plan.systemContent())
                .contains("<<<TOOL_RESULTS_DATA_ONLY>>>")
                .contains("<<<END_TOOL_RESULTS>>>")
                .contains("get_table_rows")
                .doesNotContain("规划器不该产答案");
        assertThat(plan.recall().retrievalMode()).isEqualTo("TOOL");
        assertThat(plan.recall().hits()).isEmpty();
        assertThat(plan.recall().traceId()).isEqualTo(777L);
        assertThat(plan.toolAgentMeta()).containsEntry("route", "tool")
                .containsEntry("rule", "TABLE_COUNT");
        assertThat(plan.tableIds()).containsExactly(1001L);
        assertThat(plan.stage1Ms()).isGreaterThanOrEqualTo(0);
        verify(dispatcher).execute(eq("get_table_rows"), any(), any(), any());
        // Stage1 两轮：第二轮 messages 里出现 ToolResponseMessage（tool_call_id 回填）
        assertThat(model.prompts).hasSize(2);
        List<Message> second = model.prompts.get(1).getInstructions();
        assertThat(second).anyMatch(ToolResponseMessage.class::isInstance);
        assertThat(second.get(second.size() - 1)).isInstanceOf(ToolResponseMessage.class);
    }

    @Test
    void noToolCallFallsBackAndNeverWritesTrace() {
        when(gate.evaluate(any(), any())).thenReturn(GateDecision.tool("TABLE_COUNT", 0, 0.9,
                List.of(1001L)));
        when(dispatcher.newBudget()).thenReturn(new ToolBudget(4, 8_000, 1_500));
        model.responses.add(textResponse("我可以直接回答"));

        ToolAgentService.Plan plan = service().tryHandle(1L, 7L, "随便问问", "s1");

        assertThat(plan).isNull();
        verify(dispatcher, never()).execute(any(), any(), any(), any());
        verifyNoInteractions(trace);
    }

    @Test
    void stage1ExceptionFallsBackWithoutThrowing() {
        when(gate.evaluate(any(), any())).thenReturn(GateDecision.tool("TABLE_REF", 0, null,
                List.of()));
        when(dispatcher.newBudget()).thenReturn(new ToolBudget(4, 8_000, 1_500));
        model.failure = new IllegalStateException("model down");

        ToolAgentService.Plan plan = service().tryHandle(1L, 7L, "这张表几行", "s1");

        assertThat(plan).isNull();
        verifyNoInteractions(trace);
    }

    @Test
    void allToolResultsErrorFallsBack() {
        when(gate.evaluate(any(), any())).thenReturn(GateDecision.tool("TABLE_REF", 0, null,
                List.of()));
        when(dispatcher.newBudget()).thenReturn(new ToolBudget(4, 8_000, 1_500));
        when(dispatcher.execute(any(), any(), any(), any())).thenReturn(
                ToolResult.error("get_table_rows", ToolErrorCode.INTERNAL));
        when(dispatcher.toJson(any(), any())).thenReturn("{\"ok\":false}");
        model.responses.add(toolCallResponse("get_table_rows", "{}"));
        model.responses.add(textResponse("no data"));

        ToolAgentService.Plan plan = service().tryHandle(1L, 7L, "这张表几行", "s1");

        assertThat(plan).isNull();
        verifyNoInteractions(trace);
    }

    @Test
    void budgetExhaustionFallsBackEvenWithResults() throws Exception {
        props.setMaxTotalMs(1L);
        when(gate.evaluate(any(), any())).thenReturn(GateDecision.tool("TABLE_COUNT", 0, 0.9,
                List.of(1001L)));
        when(dispatcher.newBudget())
                .thenReturn(new ToolBudget(4, 1L, 1_500));
        when(dispatcher.execute(any(), any(), any(), any())).thenReturn(ToolResult.ok(
                "get_table_rows", Map.of("rows", List.of()), new ToolResult.Meta(0, 0, 10,
                        false, 0)));
        when(dispatcher.toJson(any(), any())).thenReturn("{\"ok\":true}");
        model.delayMs = 5;
        model.responses.add(toolCallResponse("get_table_rows", "{}"));

        ToolAgentService.Plan plan = service().tryHandle(1L, 7L, "一年级三班有多少人", "s1");

        assertThat(plan).isNull();
    }

    @Test
    void gateRunsInsideTheSameBudgetSoClassifierCanSeeIt() {
        long[] now = {0L};
        ToolBudget budget = new ToolBudget(4, 8_000L, 1_500L, () -> now[0]);
        now[0] = 7_700L;   // 只剩 300ms
        when(dispatcher.newBudget()).thenReturn(budget);
        Object[] seen = new Object[2];
        when(gate.evaluate(any(), any())).thenAnswer(invocation -> {
            seen[0] = com.example.ragagent.manage.admin.table.tool.ToolBudgetContext
                    .currentBudget();
            seen[1] = com.example.ragagent.manage.admin.table.tool.ToolBudgetContext
                    .callTimeoutMsOrNull();
            return GateDecision.rag("no-rule", 0, null, List.of());
        });

        service().tryHandle(1L, 7L, "一年级三班有多少人", "s1");

        assertThat(seen[0]).isSameAs(budget);
        assertThat(seen[1]).isEqualTo(300L);   // 分类器超时必须取 min(1.5s, remaining)
    }

    @Test
    void zeroBudgetSkipsGateAndModelEntirely() {
        long[] now = {0L};
        ToolBudget budget = new ToolBudget(4, 8_000L, 1_500L, () -> now[0]);
        now[0] = 8_000L;
        when(dispatcher.newBudget()).thenReturn(budget);

        ToolAgentService.Plan plan = service().tryHandle(1L, 7L, "一年级三班有多少人", "s1");

        assertThat(plan).isNull();
        verifyNoInteractions(gate);
        assertThat(model.prompts).isEmpty();
    }

    @Test
    void disabledDoesZeroWork() {
        props.setEnabled(false);
        ToolAgentService.Plan plan = service().tryHandle(1L, 7L, "一年级三班有多少人", "s1");

        assertThat(plan).isNull();
        verifyNoInteractions(gate, dispatcher, trace);
        assertThat(model.prompts).isEmpty();
    }

    @Test
    void canonicalCallbackCarriesSchemaButRefusesFrameworkExecution() {
        ToolRegistry registry = new ToolRegistry(props);
        var spec = registry.spec(ToolRegistry.GET_TABLE_ROWS);
        CanonicalToolCallback callback = new CanonicalToolCallback(spec, dispatcher);
        when(dispatcher.toJson(any(), any()))
                .thenReturn("{\"ok\":false,\"errorCode\":\"TOOL_NOT_ALLOWED\"}");

        assertThat(callback.getToolDefinition().name()).isEqualTo("get_table_rows");
        assertThat(callback.getToolDefinition().inputSchema()).isEqualTo(spec.parametersJson());

        String denied = callback.call("{\"tableId\":\"1001\",\"columns\":[\"姓名\"]}",
                new org.springframework.ai.chat.model.ToolContext(
                        Map.of("kbId", 1L, "userId", 7L, "sessionId", "s1")));

        assertThat(denied).contains("TOOL_NOT_ALLOWED");
        // 框架自动执行入口必须拒绝：Stage1 只走 ToolAgentService 手动 dispatch（共享预算）
        verify(dispatcher, never()).execute(any(), any(), any(), any());
        verify(dispatcher, never()).execute(any(), any(), any());
    }

    @Test
    void perCallTimeoutFallsBackEvenWhenTotalRemains() {
        props.setPerCallMs(50);
        when(gate.evaluate(any(), any())).thenReturn(GateDecision.tool("TABLE_COUNT", 0, 0.9,
                List.of(1001L)));
        when(dispatcher.newBudget()).thenReturn(new ToolBudget(4, 8_000, 50));
        when(dispatcher.execute(any(), any(), any(), any())).thenReturn(ToolResult.ok(
                "get_table_rows", Map.of("rows", List.of()), new ToolResult.Meta(0, 0, 2,
                        false, 0)));
        when(dispatcher.toJson(any(), any())).thenReturn("{\"ok\":true}");
        when(trace.record(any())).thenReturn(3L);
        model.delayMs = 200;
        model.responses.add(toolCallResponse("get_table_rows", "{}"));

        ToolAgentService.Plan plan = service().tryHandle(1L, 7L, "一年级三班有多少人", "s1");

        assertThat(plan).isNull();
        assertThat(model.prompts).hasSize(1);
    }

    @Test
    void gateDurationConsumesTotalBudget() {
        long[] now = {0L};
        when(dispatcher.newBudget()).thenAnswer(invocation ->
                new ToolBudget(4, 8_000, 1_500, () -> now[0]));
        when(gate.evaluate(any(), any())).thenAnswer(invocation -> {
            now[0] += 7_000L;   // gate + probe 慢 7s
            return GateDecision.tool("TABLE_COUNT", 0, 0.9, List.of(1001L));
        });
        when(dispatcher.execute(any(), any(), any(), any())).thenReturn(ToolResult.ok(
                "get_table_rows", Map.of("rows", List.of()), new ToolResult.Meta(0, 0, 2,
                        false, 0)));
        when(dispatcher.toJson(any(), any())).thenReturn("{\"ok\":true}");
        model.delayMs = 1_200;
        model.responses.add(toolCallResponse("get_table_rows", "{}"));

        ToolAgentService.Plan plan = service().tryHandle(1L, 7L, "一年级三班有多少人", "s1");

        // 只剩 1s：单轮 1.2s 必超时回退（若 gate 不计入，剩余 8s，per-call 1.5s → 会成功）
        assertThat(plan).isNull();
    }

    @Test
    void maliciousToolNameNeverReachesMetaOrLog() {
        when(gate.evaluate(any(), any())).thenReturn(GateDecision.tool("TABLE_COUNT", 0, 0.9,
                List.of(1001L)));
        when(dispatcher.newBudget()).thenReturn(new ToolBudget(4, 8_000, 1_500));
        when(dispatcher.execute(any(), any(), any(), any())).thenReturn(ToolResult.ok(
                "get_table_rows", Map.of("rows", List.of()), new ToolResult.Meta(0, 0, 2,
                        false, 0)));
        when(dispatcher.toJson(any(), any())).thenReturn("{\"ok\":true}");
        when(trace.record(any())).thenReturn(5L);
        String evil = "evil\nFAKE 2026-01-01 INFO forged log " + "x".repeat(200);
        model.responses.add(toolCallResponse(evil, "{}"));
        model.responses.add(textResponse(""));

        ch.qos.logback.classic.Logger logger =
                (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(
                        ToolAgentService.class);
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>
                appender = new ch.qos.logback.core.read.ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        ToolAgentService.Plan plan;
        try {
            plan = service().tryHandle(1L, 7L, "一年级三班有多少人", "s1");
        } finally {
            logger.detachAppender(appender);
        }

        assertThat(plan).isNotNull();
        assertThat((List<String>) plan.toolAgentMeta().get("toolNames"))
                .containsExactly("unknown");
        String logs = appender.list.stream()
                .map(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage)
                .collect(java.util.stream.Collectors.joining("\n"));
        assertThat(logs).contains("toolNames=unknown")
                .doesNotContain("evil", "FAKE 2026-01-01", "forged log");
    }

    @Test
    void rowResultWithNextOffsetGetsPartialDataNote() {
        when(gate.evaluate(any(), any())).thenReturn(GateDecision.tool("TABLE_COUNT", 0, 0.9,
                List.of(1001L)));
        when(dispatcher.newBudget()).thenReturn(new ToolBudget(4, 8_000, 1_500));
        Map<String, Object> page = new java.util.LinkedHashMap<>();
        page.put("hasMore", true);
        page.put("nextOffset", 20);
        page.put("rows", List.of(Map.of("values", List.of("张三"))));
        when(dispatcher.execute(any(), any(), any(), any())).thenReturn(ToolResult.ok(
                "get_table_rows", page, new ToolResult.Meta(1, 1, 60, false, 0)));
        when(dispatcher.toJson(any(), any())).thenReturn("{\"ok\":true}");
        when(trace.record(any())).thenReturn(1L);
        model.responses.add(toolCallResponse("get_table_rows", "{}"));
        model.responses.add(textResponse(""));

        ToolAgentService.Plan plan = service().tryHandle(1L, 7L, "一年级三班有多少人", "s1");

        assertThat(plan).isNotNull();
        assertThat(plan.systemContent()).contains("仅部分数据");
    }

    @Test
    void rowResultAtPageLimitGetsAdviceNote() {
        when(gate.evaluate(any(), any())).thenReturn(GateDecision.tool("TABLE_COUNT", 0, 0.9,
                List.of(1001L)));
        when(dispatcher.newBudget()).thenReturn(new ToolBudget(4, 8_000, 1_500));
        Map<String, Object> page = new java.util.LinkedHashMap<>();
        page.put("hasMore", true);
        page.put("nextOffset", null);
        page.put("rows", List.of(Map.of("values", List.of("张三"))));
        when(dispatcher.execute(any(), any(), any(), any())).thenReturn(ToolResult.ok(
                "lookup_row", page, new ToolResult.Meta(1, 1, 60, false, 0)));
        when(dispatcher.toJson(any(), any())).thenReturn("{\"ok\":true}");
        when(trace.record(any())).thenReturn(1L);
        model.responses.add(toolCallResponse("lookup_row", "{}"));
        model.responses.add(textResponse(""));

        ToolAgentService.Plan plan = service().tryHandle(1L, 7L, "一年级三班有多少人", "s1");

        assertThat(plan).isNotNull();
        assertThat(plan.systemContent())
                .contains("已达分页上限，请改用 count/aggregate")
                .contains("hasMore");
    }

    @Test
    void oversizedSingleResultFallsBackInsteadOfEmptyBlock() {
        props.setMaxResultChars(256);
        when(gate.evaluate(any(), any())).thenReturn(GateDecision.tool("TABLE_COUNT", 0, 0.9,
                List.of(1001L)));
        when(dispatcher.newBudget()).thenReturn(new ToolBudget(4, 8_000, 1_500));
        when(dispatcher.execute(any(), any(), any(), any())).thenReturn(ToolResult.ok(
                "get_table_rows", Map.of("rows", List.of(Map.of("values", List.of(
                        "超长内容".repeat(200))))), new ToolResult.Meta(1, 1, 3000, true, 0)));
        when(dispatcher.toJson(any(), any())).thenReturn("{\"ok\":true}");
        model.responses.add(toolCallResponse("get_table_rows", "{}"));
        model.responses.add(textResponse(""));

        ToolAgentService.Plan plan = service().tryHandle(1L, 7L, "一年级三班有多少人", "s1");

        assertThat(plan).isNull();
        verifyNoInteractions(trace);
    }

    private static TableToolProperties props() {
        TableToolProperties properties = new TableToolProperties();
        properties.setEnabled(true);
        properties.setKbAllowlist(List.of(1L));
        return properties;
    }

    private static ChatResponse toolCallResponse(String name, String arguments) {
        AssistantMessage message = AssistantMessage.builder().content("").toolCalls(List.of(
                new AssistantMessage.ToolCall("call-1", "function", name, arguments))).build();
        return new ChatResponse(List.of(new Generation(message)));
    }

    private static ChatResponse textResponse(String text) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(text))));
    }

    /** 供意图分类器测试复用。 */
    static ChatResponse text(String text) {
        return textResponse(text);
    }

    /** 可脚本化 ChatModel：按序返回 response；可注入失败/延迟。 */
    static final class ScriptedChatModel implements ChatModel {

        final List<ChatResponse> responses = new ArrayList<>();
        final List<Prompt> prompts = new ArrayList<>();
        RuntimeException failure;
        long delayMs;

        @Override
        public ChatResponse call(Prompt prompt) {
            prompts.add(prompt);
            if (delayMs > 0) {
                try {
                    Thread.sleep(delayMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            if (failure != null) {
                throw failure;
            }
            ChatResponse response = responses.isEmpty() ? null : responses.remove(0);
            return response == null ? textResponse("") : response;
        }

        @Override
        public Flux<ChatResponse> stream(Prompt prompt) {
            return Flux.error(new UnsupportedOperationException("stage1 is non-streaming"));
        }
    }
}