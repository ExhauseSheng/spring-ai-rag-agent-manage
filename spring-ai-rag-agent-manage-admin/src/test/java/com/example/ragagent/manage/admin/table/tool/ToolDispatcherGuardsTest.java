package com.example.ragagent.manage.admin.table.tool;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.sql.SQLTimeoutException;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.dao.QueryTimeoutException;

import com.example.ragagent.manage.admin.table.TableCardRepository;
import com.example.ragagent.manage.admin.table.TableSearchService;

import tools.jackson.databind.ObjectMapper;

/**
 * 调度前置门（设计 §3.1/§3.4）：默认关零交互、kb 白名单 fail-closed、注册白名单、预算、
 * 参数哈希稳定性、search_kb 独立开关。
 */
class ToolDispatcherGuardsTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private final TableToolProperties props = new TableToolProperties();
    private final TableToolQueryService query = mock(TableToolQueryService.class);
    private final TableCardRepository repository = mock(TableCardRepository.class);
    private final TableSearchService search = mock(TableSearchService.class);

    private ToolDispatcher dispatcher() {
        ToolRegistry registry = new ToolRegistry(props);
        ResultTruncator truncator = new ResultTruncator(props, mapper);
        TableToolHandlers handlers = new TableToolHandlers(query, repository, search, truncator,
                props);
        return new ToolDispatcher(props, registry, handlers, mapper);
    }

    private static ToolContext ctx(long kbId) {
        return new ToolContext(kbId, 7L, "s1");
    }

    @Test
    void defaultOffIsZeroInteraction() {
        ToolDispatcher dispatcher = dispatcher();
        ToolResult result = dispatcher.execute(ToolRegistry.GET_TABLE_ROWS,
                ToolArgs.map("tableId", "1001", "columns", List.of("班级")), ctx(1L));

        assertThat(result.ok()).isFalse();
        assertThat(result.errorCode()).isEqualTo(ToolErrorCode.TOOL_DISABLED);
        verifyNoInteractions(query, repository, search);
    }

    @Test
    void emptyAllowlistFailsClosed() {
        props.setEnabled(true);
        ToolDispatcher dispatcher = dispatcher();
        ToolResult result = dispatcher.execute(ToolRegistry.COUNT_TABLE_ROWS,
                ToolArgs.map("tableId", "1001"), ctx(1L));

        assertThat(result.errorCode()).isEqualTo(ToolErrorCode.KB_NOT_ALLOWED);
        verifyNoInteractions(query, repository, search);
    }

    @Test
    void kbOutsideAllowlistRejected() {
        props.setEnabled(true);
        props.setKbAllowlist(List.of(1L));
        ToolDispatcher dispatcher = dispatcher();
        ToolResult result = dispatcher.execute(ToolRegistry.COUNT_TABLE_ROWS,
                ToolArgs.map("tableId", "1001"), ctx(2L));

        assertThat(result.errorCode()).isEqualTo(ToolErrorCode.KB_NOT_ALLOWED);
        verifyNoInteractions(query);
    }

    @Test
    void unknownAndUnregisteredToolsRejected() {
        props.setEnabled(true);
        props.setKbAllowlist(List.of(1L));
        ToolDispatcher dispatcher = dispatcher();

        assertThat(dispatcher.execute("delete_everything", ToolArgs.map(), ctx(1L)).errorCode())
                .isEqualTo(ToolErrorCode.TOOL_NOT_ALLOWED);
        assertThat(dispatcher.execute(ToolRegistry.SEARCH_KB,
                ToolArgs.map("query", "x"), ctx(1L)).errorCode())
                .isEqualTo(ToolErrorCode.TOOL_NOT_ALLOWED);
        verifyNoInteractions(query, repository, search);
    }

    @Test
    void searchKbSwitchOnStillNotRegisteredInB1() {
        props.setEnabled(true);
        props.setKbAllowlist(List.of(1L));
        props.setSearchKbEnabled(true);
        ToolDispatcher dispatcher = dispatcher();

        ToolResult result = dispatcher.execute(ToolRegistry.SEARCH_KB,
                ToolArgs.map("query", "x"), ctx(1L));
        assertThat(result.errorCode()).isEqualTo(ToolErrorCode.TOOL_NOT_ALLOWED);
        assertThat(result.message()).doesNotContain("x");
    }

    /** P2-2：4 次调用每次最多 2s，总预算 8s 必须刚好用满而不再多给。 */
    @Test
    void fourCallsOfTwoSecondsStayWithinEightSecondBudget() {
        long[] now = {0L};
        ToolBudget budget = new ToolBudget(4, 8_000L, 2_000L, () -> now[0]);

        for (int i = 0; i < 4; i++) {
            assertThat(budget.acquire()).as("call " + i).isTrue();
            assertThat(budget.callTimeoutMs()).as("timeout " + i).isEqualTo(2_000L);
            now[0] += 2_000L;
            assertThat(budget.remainingTotalMs()).isEqualTo(8_000L - now[0]);
        }
        assertThat(budget.acquire()).isFalse();
        assertThat(budget.callTimeoutMs()).isZero();
    }

    @Test
    void callTimeoutShrinksWhenRemainingBudgetIsSmallerThanPerCall() {
        long[] now = {0L};
        ToolBudget budget = new ToolBudget(4, 8_000L, 1_500L, () -> now[0]);

        now[0] = 7_200L;
        assertThat(budget.callTimeoutMs()).isEqualTo(800L);
        now[0] = 8_000L;
        assertThat(budget.callTimeoutMs()).isZero();
    }

    @Test
    void budgetStopsAfterMaxCalls() {
        props.setEnabled(true);
        props.setKbAllowlist(List.of(1L));
        ToolDispatcher dispatcher = dispatcher();
        when(query.count(any(), anyLong(), any())).thenReturn(0L);
        ToolBudget budget = new ToolBudget(1, 8_000L, 1_500L);

        ToolResult first = dispatcher.execute(ToolRegistry.COUNT_TABLE_ROWS,
                ToolArgs.map("tableId", "1001"), ctx(1L), budget);
        ToolResult second = dispatcher.execute(ToolRegistry.COUNT_TABLE_ROWS,
                ToolArgs.map("tableId", "1001"), ctx(1L), budget);

        assertThat(first.ok()).isTrue();
        assertThat(first.data()).containsEntry("count", 0L);
        assertThat(second.errorCode()).isEqualTo(ToolErrorCode.BUDGET_EXCEEDED);
        assertThat(budget.calls()).isEqualTo(1);
    }

    @Test
    void totalBudgetExhaustionAlsoBlocks() {
        props.setEnabled(true);
        props.setKbAllowlist(List.of(1L));
        ToolDispatcher dispatcher = dispatcher();
        when(query.count(any(), anyLong(), any())).thenReturn(0L);
        ToolBudget budget = new ToolBudget(10, 1L, 1_500L);

        sleep(5);
        ToolResult result = dispatcher.execute(ToolRegistry.COUNT_TABLE_ROWS,
                ToolArgs.map("tableId", "1001"), ctx(1L), budget);

        assertThat(result.errorCode()).isEqualTo(ToolErrorCode.BUDGET_EXCEEDED);
    }

    @Test
    void springQueryTimeoutMapsToTimeoutNotInternal() {
        props.setEnabled(true);
        props.setKbAllowlist(List.of(1L));
        ToolDispatcher dispatcher = dispatcher();
        when(query.count(any(), anyLong(), any()))
                .thenThrow(new QueryTimeoutException("timeout"));

        ToolResult result = dispatcher.execute(ToolRegistry.COUNT_TABLE_ROWS,
                ToolArgs.map("tableId", "1001"), ctx(1L));

        assertThat(result.ok()).isFalse();
        assertThat(result.errorCode()).isEqualTo(ToolErrorCode.TIMEOUT);
        assertThat(result.message()).doesNotContain("timeout");
    }

    @Test
    void jdbcSqlTimeoutInCauseChainAlsoMapsToTimeout() {
        props.setEnabled(true);
        props.setKbAllowlist(List.of(1L));
        ToolDispatcher dispatcher = dispatcher();
        when(query.count(any(), anyLong(), any())).thenThrow(
                new RuntimeException(new SQLTimeoutException("statement canceled")));

        ToolResult result = dispatcher.execute(ToolRegistry.COUNT_TABLE_ROWS,
                ToolArgs.map("tableId", "1001"), ctx(1L));

        assertThat(result.errorCode()).isEqualTo(ToolErrorCode.TIMEOUT);
        assertThat(result.message()).doesNotContain("statement canceled");
    }

    @Test
    void nonTimeoutRuntimeFailureStaysInternal() {
        props.setEnabled(true);
        props.setKbAllowlist(List.of(1L));
        ToolDispatcher dispatcher = dispatcher();
        when(query.count(any(), anyLong(), any()))
                .thenThrow(new IllegalStateException("boom"));

        ToolResult result = dispatcher.execute(ToolRegistry.COUNT_TABLE_ROWS,
                ToolArgs.map("tableId", "1001"), ctx(1L));

        assertThat(result.errorCode()).isEqualTo(ToolErrorCode.INTERNAL);
        assertThat(result.message()).doesNotContain("boom");
    }

    @Test
    void argsHashIsStableAcrossKeyOrderAndChangesWithValues() {
        ToolDispatcher dispatcher = dispatcher();
        Map<String, Object> a = ToolArgs.map("tableId", "1001", "columns", List.of("班级"),
                "limit", 5);
        Map<String, Object> b = ToolArgs.map("limit", 5, "columns", List.of("班级"),
                "tableId", "1001");

        assertThat(dispatcher.argsHash(a)).isEqualTo(dispatcher.argsHash(b));
        assertThat(dispatcher.argsHash(a)).hasSize(64);
        assertThat(dispatcher.argsHash(ToolArgs.map("tableId", "1002", "columns",
                List.of("班级"), "limit", 5))).isNotEqualTo(dispatcher.argsHash(a));
    }

    @Test
    void toolErrorJsonCarriesStableCodeOnly() {
        props.setEnabled(true);
        props.setKbAllowlist(List.of(1L));
        ToolDispatcher dispatcher = dispatcher();
        ToolResult result = dispatcher.execute("unknown_tool", ToolArgs.map(), ctx(1L));

        String json = dispatcher.toJson("unknown_tool", result);
        assertThat(json).contains("\"ok\":false").contains("\"errorCode\":\"TOOL_NOT_ALLOWED\"")
                .contains("\"message\":\"工具不可用\"");
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}