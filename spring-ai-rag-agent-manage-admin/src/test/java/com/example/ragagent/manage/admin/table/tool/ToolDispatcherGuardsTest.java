package com.example.ragagent.manage.admin.table.tool;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.sql.SQLTimeoutException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.dao.QueryTimeoutException;

import com.example.ragagent.manage.admin.table.TableCardRepository;
import com.example.ragagent.manage.admin.table.TableCardRepository.StoredColumn;
import com.example.ragagent.manage.admin.table.TableCardRepository.StoredTable;
import com.example.ragagent.manage.admin.table.TableCardRepository.TableMeta;
import com.example.ragagent.manage.admin.table.TableSearchService;
import com.example.ragagent.manage.admin.table.TableSearchService.ColumnSummary;
import com.example.ragagent.manage.admin.table.TableSearchService.TableHit;
import com.example.ragagent.manage.admin.table.tool.TableToolQueryService.GroupResult;
import com.example.ragagent.manage.admin.table.tool.TableToolQueryService.ResolvedTable;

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
    private final com.example.ragagent.manage.admin.recall.RecallService recallService =
            mock(com.example.ragagent.manage.admin.recall.RecallService.class);

    private static final java.util.concurrent.ExecutorService SEARCH_KB_POOL =
            java.util.concurrent.Executors.newFixedThreadPool(2);
    private static final org.springframework.core.task.AsyncTaskExecutor SEARCH_KB_EXECUTOR =
            new org.springframework.core.task.support.TaskExecutorAdapter(SEARCH_KB_POOL);

    @org.junit.jupiter.api.AfterAll
    static void shutdownPool() {
        SEARCH_KB_POOL.shutdownNow();
    }

    private ToolDispatcher dispatcher() {
        ToolRegistry registry = new ToolRegistry(props);
        ResultTruncator truncator = new ResultTruncator(props, mapper);
        TableToolHandlers handlers = new TableToolHandlers(query, repository,
                new TableDiscoveryService(search, repository), truncator, props, recallService,
                SEARCH_KB_EXECUTOR);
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
    void searchKbExecutesOnlyWhenSwitchOnAndReturnsChunks() {
        props.setEnabled(true);
        props.setKbAllowlist(List.of(1L));
        props.setSearchKbEnabled(true);
        when(recallService.recallForTool(anyLong(), anyString(),
                org.mockito.ArgumentMatchers.anyInt(),
                org.mockito.ArgumentMatchers.anyDouble()))
                .thenReturn(new com.example.ragagent.manage.admin.recall.dto.RecallResult(
                        0, 0.0, List.of(), "x"));
        ToolDispatcher dispatcher = dispatcher();

        ToolResult result = dispatcher.execute(ToolRegistry.SEARCH_KB,
                ToolArgs.map("query", "x"), ctx(1L));

        assertThat(result.ok()).isTrue();
        assertThat(result.data()).containsEntry("returned", 0)
                .containsEntry("truncated", false);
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
    void searchTablesFallsBackToExactWhenSearchServiceThrows() {
        props.setEnabled(true);
        props.setKbAllowlist(List.of(1L));
        ToolDispatcher dispatcher = dispatcher();
        StoredTable table = new StoredTable(1001L, 1L, 1L, "一年级三班花名册", null, null, 1, 4,
                "EXTRACTED", 1);
        when(search.searchTables(anyLong(), anyString(), anyInt()))
                .thenThrow(new IllegalStateException("milvus down"));
        when(repository.findUsableTables(1L)).thenReturn(List.of(table));
        when(repository.exactCandidates(anyLong(), anyString(), anyInt()))
                .thenReturn(Map.of(1001L, 0.85));
        when(repository.findValidTable(1001L, 1L)).thenReturn(new TableMeta(table,
                List.of(new StoredColumn(0, "班级", "班级", "TEXT", "DIM", false))));

        ToolResult result = dispatcher.execute(ToolRegistry.SEARCH_TABLES,
                ToolArgs.map("query", "一年级三班"), ctx(1L));

        assertThat(result.ok()).isTrue();
        assertThat(result.data()).containsEntry("returned", 1);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> tables = (List<Map<String, Object>>) result.data().get("tables");
        assertThat(tables.get(0)).containsEntry("tableId", "1001")
                .containsEntry("score", 0.85);
    }

    @Test
    void wideSchemasAndAggregatesAreCharCapped() {
        props.setEnabled(true);
        props.setKbAllowlist(List.of(1L));
        props.setMaxResultChars(600);
        ToolDispatcher dispatcher = dispatcher();
        StoredTable table = new StoredTable(1001L, 1L, 1L, "花名册", null, null, 1, 4,
                "EXTRACTED", 1);
        List<StoredColumn> manyColumns = new ArrayList<>();
        for (int i = 0; i < 60; i++) {
            manyColumns.add(new StoredColumn(i, "很长很长的列名" + i, "很长很长的列名" + i,
                    "TEXT", "DIM", false));
        }
        when(repository.findUsableTables(1L)).thenReturn(List.of(table));
        when(search.searchTables(anyLong(), anyString(), anyInt()))
                .thenReturn(List.of(new TableHit(1001L, "花名册", 0.9, 1,
                        summaries(manyColumns), 4, null, null)));

        ToolResult searchResult = dispatcher.execute(ToolRegistry.SEARCH_TABLES,
                ToolArgs.map("query", "花名册"), ctx(1L));
        assertThat(searchResult.data()).containsEntry("truncated", true);
        assertThat(searchResult.meta().bytes()).isLessThanOrEqualTo(600);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> searched = (List<Map<String, Object>>)
                searchResult.data().get("tables");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> searchedColumns =
                (List<Map<String, Object>>) searched.get(0).get("columns");
        assertThat(searchedColumns.size()).isLessThan(60);

        when(query.requireTable(any(), anyLong()))
                .thenReturn(new ResolvedTable(table, manyColumns));
        ToolResult schemaResult = dispatcher.execute(ToolRegistry.GET_TABLE_SCHEMA,
                ToolArgs.map("tableId", "1001"), ctx(1L));
        assertThat(schemaResult.data()).containsEntry("truncated", true);
        assertThat(schemaResult.meta().bytes()).isLessThanOrEqualTo(600);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> schemaColumns =
                (List<Map<String, Object>>) schemaResult.data().get("columns");
        assertThat(schemaColumns.size()).isLessThan(60);

        List<GroupResult> groups = new ArrayList<>();
        for (int i = 0; i < 50; i++) {
            groups.add(new GroupResult(List.of("键" + i), 1L));
        }
        when(query.aggregate(any(), anyLong(), anyString(), any(), any(), any(), anyInt()))
                .thenReturn(groups);
        ToolResult aggregateResult = dispatcher.execute(ToolRegistry.AGGREGATE_TABLE,
                ToolArgs.map("tableId", "1001", "metric", "count", "groupBy", List.of()),
                ctx(1L));
        assertThat(aggregateResult.data()).containsEntry("truncated", true);
        assertThat(aggregateResult.meta().bytes()).isLessThanOrEqualTo(600);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> aggregateGroups =
                (List<Map<String, Object>>) aggregateResult.data().get("groups");
        assertThat(aggregateGroups.size()).isLessThan(50);
    }

    @Test
    void oversizedCaptionDropsTableInsteadOfBreakingCharCap() {
        props.setEnabled(true);
        props.setKbAllowlist(List.of(1L));
        props.setMaxResultChars(300);
        ToolDispatcher dispatcher = dispatcher();
        StoredTable table = new StoredTable(1001L, 1L, 1L, "花名册", null, null, 1, 4,
                "EXTRACTED", 1);
        when(repository.findUsableTables(1L)).thenReturn(List.of(table));
        when(search.searchTables(anyLong(), anyString(), anyInt()))
                .thenReturn(List.of(new TableHit(1001L, "长".repeat(400), 0.9, 1,
                        List.of(), 4, null, null)));

        ToolResult result = dispatcher.execute(ToolRegistry.SEARCH_TABLES,
                ToolArgs.map("query", "花名册"), ctx(1L));

        assertThat(result.data()).containsEntry("returned", 0)
                .containsEntry("truncated", true);
        assertThat(result.meta().bytes()).isLessThanOrEqualTo(300);
    }

    private static List<ColumnSummary> summaries(List<StoredColumn> columns) {
        List<ColumnSummary> out = new ArrayList<>();
        for (StoredColumn column : columns) {
            out.add(new ColumnSummary(column.colIndex(), column.headerText(),
                    column.normalizedName(), column.inferredType(), column.semanticGroup(),
                    column.needsReview()));
        }
        return out;
    }

    @Test
    void searchKbContentIsCharCapped() {
        props.setEnabled(true);
        props.setKbAllowlist(List.of(1L));
        props.setSearchKbEnabled(true);
        props.setMaxResultChars(600);
        when(recallService.recallForTool(anyLong(), anyString(),
                org.mockito.ArgumentMatchers.anyInt(),
                org.mockito.ArgumentMatchers.anyDouble()))
                .thenReturn(new com.example.ragagent.manage.admin.recall.dto.RecallResult(
                        0, 0.0, List.of(new com.example.ragagent.manage.admin.recall.dto
                                .RecallResult.Hit(1, 0.9, 9L, "a.md", 1, 11L,
                                "段落内容".repeat(2000))), "x"));
        ToolDispatcher dispatcher = dispatcher();

        ToolResult result = dispatcher.execute(ToolRegistry.SEARCH_KB,
                ToolArgs.map("query", "x"), ctx(1L));

        assertThat(result.ok()).isTrue();
        assertThat(result.data()).containsEntry("truncated", true);
        assertThat(result.meta().bytes()).isLessThanOrEqualTo(600);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> chunks =
                (List<Map<String, Object>>) result.data().get("chunks");
        for (Map<String, Object> chunk : chunks) {
            assertThat(String.valueOf(chunk.get("content")).length()).isLessThanOrEqualTo(1200);
        }
    }

    @Test
    void searchTablesFallsBackToEntityTokensForNaturalQuestion() {
        props.setEnabled(true);
        props.setKbAllowlist(List.of(1L));
        ToolDispatcher dispatcher = dispatcher();
        StoredTable table = new StoredTable(1001L, 1L, 1L, "一年级三班花名册", null, null, 1, 4,
                "EXTRACTED", 1);
        when(search.searchTables(anyLong(), anyString(), anyInt())).thenReturn(List.of());
        when(repository.findUsableTables(1L)).thenReturn(List.of(table));
        when(repository.exactCandidates(anyLong(), anyString(), anyInt()))
                .thenReturn(Map.of());
        when(repository.exactCandidates(1L, "一年级三班花名册", 10))
                .thenReturn(Map.of(1001L, 0.85));
        when(repository.findValidTable(1001L, 1L)).thenReturn(new TableMeta(table,
                List.of(new StoredColumn(0, "班级", "班级", "TEXT", "DIM", false))));

        ToolResult result = dispatcher.execute(ToolRegistry.SEARCH_TABLES,
                ToolArgs.map("query", "查一年级三班花名册的金额"), ctx(1L));

        assertThat(result.ok()).isTrue();
        assertThat(result.data()).containsEntry("returned", 1);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> tables = (List<Map<String, Object>>) result.data().get("tables");
        assertThat(tables.get(0)).containsEntry("tableId", "1001");
    }

    @Test
    void searchKbTimesOutUsingSharedToolBudget() {
        props.setEnabled(true);
        props.setKbAllowlist(List.of(1L));
        props.setSearchKbEnabled(true);
        props.setPerCallMs(50);
        when(recallService.recallForTool(anyLong(), anyString(),
                org.mockito.ArgumentMatchers.anyInt(),
                org.mockito.ArgumentMatchers.anyDouble())).thenAnswer(invocation -> {
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return new com.example.ragagent.manage.admin.recall.dto.RecallResult(
                    0, 0.0, List.of(), "x");
        });
        ToolDispatcher dispatcher = dispatcher();

        ToolResult result = dispatcher.execute(ToolRegistry.SEARCH_KB,
                ToolArgs.map("query", "x"), ctx(1L));

        assertThat(result.errorCode()).isEqualTo(ToolErrorCode.TIMEOUT);
    }

    @Test
    void searchKbClippedContentSetsTruncated() {
        props.setEnabled(true);
        props.setKbAllowlist(List.of(1L));
        props.setSearchKbEnabled(true);
        when(recallService.recallForTool(anyLong(), anyString(),
                org.mockito.ArgumentMatchers.anyInt(),
                org.mockito.ArgumentMatchers.anyDouble()))
                .thenReturn(new com.example.ragagent.manage.admin.recall.dto.RecallResult(
                        0, 0.0, List.of(new com.example.ragagent.manage.admin.recall.dto
                                .RecallResult.Hit(1, 0.9, 9L, "a.md", 1, 11L,
                                "段落".repeat(700))), "x"));
        ToolDispatcher dispatcher = dispatcher();

        ToolResult result = dispatcher.execute(ToolRegistry.SEARCH_KB,
                ToolArgs.map("query", "x"), ctx(1L));

        assertThat(result.ok()).isTrue();
        assertThat(result.data()).containsEntry("returned", 1)
                .containsEntry("truncated", true);
    }

    @Test
    void dispatcherRestoresOuterBudgetAfterInnerCall() {
        props.setEnabled(true);
        props.setKbAllowlist(List.of(1L));
        ToolDispatcher dispatcher = dispatcher();
        when(query.count(any(), anyLong(), any())).thenReturn(0L);
        ToolBudget outer = new ToolBudget(4, 8_000, 1_500);
        ToolBudgetContext.set(outer);
        try {
            dispatcher.execute(ToolRegistry.COUNT_TABLE_ROWS,
                    ToolArgs.map("tableId", "1001"), ctx(1L), new ToolBudget(4, 8_000, 1_500));
            // save/restore 语义：内层结束不能 clear 掉外层（否则 Stage1 gate 发布的预算丢失）
            assertThat(ToolBudgetContext.currentBudget()).isSameAs(outer);
        } finally {
            ToolBudgetContext.clear();
        }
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