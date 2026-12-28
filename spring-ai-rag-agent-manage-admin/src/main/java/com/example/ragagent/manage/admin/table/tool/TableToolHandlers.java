package com.example.ragagent.manage.admin.table.tool;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.stereotype.Service;

import com.example.ragagent.manage.admin.table.TableCardRepository;
import com.example.ragagent.manage.admin.table.TableCardRepository.StoredColumn;
import com.example.ragagent.manage.admin.table.TableSearchService;
import com.example.ragagent.manage.admin.table.TableSearchService.ColumnSummary;
import com.example.ragagent.manage.admin.table.TableSearchService.TableHit;
import com.example.ragagent.manage.admin.table.tool.TableToolQueryService.ColumnHeader;
import com.example.ragagent.manage.admin.table.tool.TableToolQueryService.GroupResult;
import com.example.ragagent.manage.admin.table.tool.TableToolQueryService.ResolvedTable;
import com.example.ragagent.manage.admin.table.tool.TableToolQueryService.RowPage;

/**
 * 9 只工具的**执行体**（纯逻辑，无 @Tool 注解；{@link TableTools} 与 {@link ToolDispatcher} 共用）。
 *
 * <p>参数一律经 {@link ToolArgs} 校验、表/列一律经 {@link TableToolQueryService} 校验；
 * 本类不拼 SQL、不读日志原文、不写库。结果按设计 §1 的结构组装。</p>
 */
@Service
public class TableToolHandlers {

    @FunctionalInterface
    public interface ToolHandler {
        ToolResult handle(Map<String, Object> args, ToolContext ctx);
    }

    private static final int MAX_SCHEMA_COLUMNS = 200;

    private final TableToolQueryService query;
    private final TableCardRepository repository;
    private final TableDiscoveryService discovery;
    private final ResultTruncator truncator;
    private final TableToolProperties props;
    private final com.example.ragagent.manage.admin.recall.RecallService recallService;
    private final org.springframework.core.task.AsyncTaskExecutor searchKbExecutor;
    private final Map<String, ToolHandler> handlers;

    public TableToolHandlers(TableToolQueryService query, TableCardRepository repository,
                             TableDiscoveryService discovery, ResultTruncator truncator,
                             TableToolProperties props,
                             com.example.ragagent.manage.admin.recall.RecallService recallService,
                             @org.springframework.beans.factory.annotation.Qualifier("searchKbExecutor")
                             org.springframework.core.task.AsyncTaskExecutor searchKbExecutor) {
        this.query = query;
        this.repository = repository;
        this.discovery = discovery;
        this.truncator = truncator;
        this.props = props;
        this.recallService = recallService;
        this.searchKbExecutor = searchKbExecutor;
        Map<String, ToolHandler> map = new LinkedHashMap<>();
        map.put(ToolRegistry.SEARCH_TABLES, this::searchTables);
        map.put(ToolRegistry.GET_TABLE_SCHEMA, this::getTableSchema);
        map.put(ToolRegistry.GET_TABLE_ROWS, this::getTableRows);
        map.put(ToolRegistry.COUNT_TABLE_ROWS, this::countTableRows);
        map.put(ToolRegistry.AGGREGATE_TABLE, this::aggregateTable);
        map.put(ToolRegistry.DISTINCT_VALUES, this::distinctValues);
        map.put(ToolRegistry.LOOKUP_ROW, this::lookupRow);
        map.put(ToolRegistry.RANK_ROWS, this::rankRows);
        map.put(ToolRegistry.SEARCH_KB, this::searchKb);
        this.handlers = Map.copyOf(map);
    }

    public ToolHandler handler(String name) {
        return name == null ? null : handlers.get(name);
    }

    // ===== search_tables =====

    ToolResult searchTables(Map<String, Object> args, ToolContext ctx) {
        String queryText = ToolArgs.string(args, "query", 1, 200);
        int topK = ToolArgs.intArg(args, "topK", 1, 10, 5);
        if (repository.findUsableTables(ctx.kbId()).isEmpty()) {
            throw new ToolValidationException(ToolErrorCode.KB_NO_TABLES, null);
        }
        List<TableHit> hits = discovery.discover(ctx.kbId(), queryText, topK);
        List<Map<String, Object>> tables = new ArrayList<>(hits.size());
        boolean truncated = false;
        // 每个表分到「总预算/表数 − 固定字段开销」，避免每个 columns 都塞满 12k 后父层超限
        int perTableBudget = Math.max(64, truncator.maxChars()
                / Math.max(1, hits.size()) - 160);
        for (TableHit hit : hits) {
            Map<String, Object> table = new LinkedHashMap<>();
            table.put("tableId", Long.toString(hit.tableId()));
            table.put("caption", hit.caption());
            table.put("score", hit.score());
            table.put("schemaVersion", hit.schemaVersion());
            table.put("rowCount", hit.rowCount());
            List<Map<String, Object>> columns = new ArrayList<>();
            for (ColumnSummary column : hit.columns()) {
                columns.add(columnMeta(column.headerText(), column.inferredType(),
                        column.semanticGroup(), column.needsReview()));
            }
            ResultTruncator.LimitedList<Map<String, Object>> columnLimited =
                    truncator.limitChars(columns, perTableBudget);
            truncated |= columnLimited.truncated();
            table.put("columns", columnLimited.values());
            tables.add(table);
        }
        ResultTruncator.LimitedList<Map<String, Object>> tableLimited =
                truncator.limitChars(tables);
        truncated |= tableLimited.truncated();
        List<Map<String, Object>> finalTables = tableLimited.values();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("tables", finalTables);
        data.put("returned", finalTables.size());
        data.put("truncated", truncated);
        return ok(ToolRegistry.SEARCH_TABLES, data, finalTables.size(), 0, truncated);
    }

    // ===== get_table_schema =====

    ToolResult getTableSchema(Map<String, Object> args, ToolContext ctx) {
        long tableId = ToolArgs.tableId(args);
        ResolvedTable resolved = query.requireTable(ctx, tableId);
        List<Map<String, Object>> columns = new ArrayList<>();
        int limit = Math.min(MAX_SCHEMA_COLUMNS, resolved.columns().size());
        for (int i = 0; i < limit; i++) {
            StoredColumn column = resolved.columns().get(i);
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("colIndex", column.colIndex());
            entry.put("name", column.headerText());
            entry.put("normalizedName", column.normalizedName());
            entry.put("type", column.inferredType());
            entry.put("group", column.semanticGroup());
            entry.put("needsReview", column.needsReview());
            columns.add(entry);
        }
        ResultTruncator.LimitedList<Map<String, Object>> columnLimited =
                truncator.limitChars(columns, Math.max(64, truncator.maxChars() - 200));
        boolean truncated = limit < resolved.columns().size() || columnLimited.truncated();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("tableId", Long.toString(resolved.table().tableId()));
        data.put("caption", resolved.table().caption());
        data.put("schemaVersion", resolved.table().schemaVersion());
        data.put("rowCount", resolved.table().dataRowCount());
        data.put("columns", columnLimited.values());
        data.put("truncated", truncated);
        return ok(ToolRegistry.GET_TABLE_SCHEMA, data, 0, 0, truncated);
    }

    // ===== get_table_rows / lookup_row / rank_rows =====

    ToolResult getTableRows(Map<String, Object> args, ToolContext ctx) {
        long tableId = ToolArgs.tableId(args);
        List<String> columns = ToolArgs.columns(args, 1, 20);
        List<ToolFilter> filters = ToolArgs.filters(args, ToolFilterValidator.MAX_FILTERS);
        ToolArgs.OrderBy orderBy = args.get("orderBy") == null
                ? null : ToolArgs.orderBy(args, "asc");
        int limit = ToolArgs.intArg(args, "limit", 1, props.getMaxRows(),
                Math.min(20, props.getMaxRows()));
        int offset = ToolArgs.intArg(args, "offset", 0, 1_000, 0);
        return rowsResult(ToolRegistry.GET_TABLE_ROWS, ctx, tableId, columns, filters, orderBy,
                limit, offset, true);
    }

    ToolResult lookupRow(Map<String, Object> args, ToolContext ctx) {
        long tableId = ToolArgs.tableId(args);
        String columnName = ToolArgs.string(args, "column", 1, 128);
        Object value = ToolArgs.scalar(args, "value");
        List<String> columns = ToolArgs.columns(args, 1, 20);
        int limit = ToolArgs.intArg(args, "limit", 1, 5, 5);
        List<ToolFilter> filters = List.of(new ToolFilter(columnName, "eq", value));
        return rowsResult(ToolRegistry.LOOKUP_ROW, ctx, tableId, columns, filters, null,
                limit, 0, false);
    }

    ToolResult rankRows(Map<String, Object> args, ToolContext ctx) {
        long tableId = ToolArgs.tableId(args);
        ToolArgs.OrderBy orderBy = ToolArgs.orderBy(args, "desc");
        List<String> columns = ToolArgs.columns(args, 1, 20);
        List<ToolFilter> filters = ToolArgs.filters(args, ToolFilterValidator.MAX_FILTERS);
        int limit = ToolArgs.intArg(args, "limit", 1, props.getMaxRows(), 10);
        return rowsResult(ToolRegistry.RANK_ROWS, ctx, tableId, columns, filters, orderBy,
                limit, 0, false);
    }

    private ToolResult rowsResult(String tool, ToolContext ctx, long tableId,
                                  List<String> columns, List<ToolFilter> filters,
                                  ToolArgs.OrderBy orderBy, int limit, int offset,
                                  boolean exposeNextOffset) {
        // 多取 1 行用于判断「还有更多」：截断标记必须覆盖 limit 与 cells/chars 两类上限
        RowPage page = query.rows(ctx, tableId, columns, filters, orderBy,
                Math.min(limit + 1, TableToolQueryService.MAX_FETCH_ROWS), offset);
        boolean more = page.rows().size() > limit;
        List<Map<String, Object>> visible = more
                ? page.rows().subList(0, limit) : page.rows();
        ResultTruncator.LimitedRows limited = truncator.limitRows(visible,
                page.columns().size());
        List<Map<String, Object>> columnMeta = new ArrayList<>(page.columns().size());
        for (ColumnHeader header : page.columns()) {
            columnMeta.add(columnMeta(header.name(), header.type(), null, false));
        }
        // 用户显式 limit 的裁剪不算“截断”；hasMore 供分页（超出本次返回的还有数据）
        boolean truncated = limited.truncated()
                || (more && limit >= props.getMaxRows());
        boolean hasMore = more || limited.truncated();
        // 只有 get_table_rows 有 offset 入参、可执行翻页；lookup/rank 固定 offset=0，nextOffset 必须 null
        int next = offset + limited.rows().size();
        Integer nextOffset = hasMore && exposeNextOffset && next <= 1_000 ? next : null;
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("columns", columnMeta);
        data.put("rows", limited.rows());
        data.put("returned", limited.rows().size());
        data.put("hasMore", hasMore);
        data.put("nextOffset", nextOffset);
        data.put("truncated", truncated);
        return ok(tool, data, limited.rows().size(), limited.cells(), truncated);
    }

    // ===== count_table_rows =====

    ToolResult countTableRows(Map<String, Object> args, ToolContext ctx) {
        long tableId = ToolArgs.tableId(args);
        List<ToolFilter> filters = ToolArgs.filters(args, ToolFilterValidator.MAX_FILTERS);
        long count = query.count(ctx, tableId, filters);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("count", count);
        data.put("scope", "rows");
        data.put("truncated", false);
        return ok(ToolRegistry.COUNT_TABLE_ROWS, data, 0, 0, false);
    }

    // ===== aggregate_table =====

    ToolResult aggregateTable(Map<String, Object> args, ToolContext ctx) {
        long tableId = ToolArgs.tableId(args);
        String metric = ToolArgs.string(args, "metric", 1, 16);
        List<String> groupBy = stringList(args, "groupBy", props.getMaxGroupBy());
        List<ToolFilter> filters = ToolArgs.filters(args, ToolFilterValidator.MAX_FILTERS);
        int limit = ToolArgs.intArg(args, "limit", 1, props.getMaxRows(),
                Math.min(20, props.getMaxRows()));
        String metricColumn = null;
        if (!"count".equals(metric)) {
            metricColumn = ToolArgs.string(args, "column", 1, 128);
        } else if (args.get("column") != null) {
            metricColumn = ToolArgs.string(args, "column", 1, 128);
        }
        ResolvedTable resolved = query.requireTable(ctx, tableId);
        List<Map<String, Object>> groupMeta = new ArrayList<>(groupBy.size());
        for (String name : groupBy) {
            StoredColumn column = query.requireColumn(resolved.columns(), name);
            groupMeta.add(columnMeta(column.headerText(), column.inferredType(), null, false));
        }
        // 多取 1 组用于判定「还有更多组」：limit 裁剪要标记 truncated
        List<GroupResult> groups = query.aggregate(ctx, tableId, metric, metricColumn, groupBy,
                filters, limit + 1);
        ResultTruncator.LimitedList<GroupResult> limited = truncator.limitList(groups, limit);
        List<Map<String, Object>> groupRows = new ArrayList<>(limited.values().size());
        for (GroupResult group : limited.values()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("keys", group.keys());
            row.put("value", group.value());
            groupRows.add(row);
        }
        ResultTruncator.LimitedList<Map<String, Object>> charLimited =
                truncator.limitChars(groupRows, Math.max(64, truncator.maxChars() - 200));
        boolean truncated = limited.truncated() || charLimited.truncated();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("metric", metric);
        data.put("groupBy", groupMeta);
        data.put("groups", charLimited.values());
        data.put("returned", charLimited.values().size());
        data.put("truncated", truncated);
        return ok(ToolRegistry.AGGREGATE_TABLE, data, charLimited.values().size(), 0,
                truncated);
    }

    // ===== distinct_values =====

    ToolResult distinctValues(Map<String, Object> args, ToolContext ctx) {
        long tableId = ToolArgs.tableId(args);
        String columnName = ToolArgs.string(args, "column", 1, 128);
        List<ToolFilter> filters = ToolArgs.filters(args, ToolFilterValidator.MAX_FILTERS);
        int limit = ToolArgs.intArg(args, "limit", 1, props.getMaxDistinct(),
                Math.min(50, props.getMaxDistinct()));
        ResolvedTable resolved = query.requireTable(ctx, tableId);
        StoredColumn column = query.requireColumn(resolved.columns(), columnName);
        List<Object> values = query.distinct(ctx, tableId, columnName, filters, limit);
        ResultTruncator.LimitedList<Object> limited = truncator.limitList(values, limit);
        ResultTruncator.LimitedList<Object> charLimited = truncator.limitChars(limited.values());
        limited = new ResultTruncator.LimitedList<>(charLimited.values(),
                limited.truncated() || charLimited.truncated());
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("column", column.headerText());
        data.put("values", limited.values());
        data.put("returned", limited.values().size());
        data.put("truncated", limited.truncated());
        return ok(ToolRegistry.DISTINCT_VALUES, data, limited.values().size(), 0,
                limited.truncated());
    }

    // ===== search_kb（B6 才实现；B1 明确拒绝） =====

    ToolResult searchKb(Map<String, Object> args, ToolContext ctx) {
        if (!props.isSearchKbEnabled()) {
            return ToolResult.error(ToolRegistry.SEARCH_KB, ToolErrorCode.TOOL_NOT_ALLOWED);
        }
        String queryText = ToolArgs.string(args, "query", 1, 200);
        int topK = ToolArgs.intArg(args, "topK", 1, 10, 5);
        // P1：tool 专用无 trace 入口；P2：墙钟超时用 ToolBudget 的 min(perCall, remaining)
        long timeoutMs = ToolBudgetContext.callTimeoutMs(props.getPerCallMs());
        if (timeoutMs <= 0) {
            throw new ToolValidationException(ToolErrorCode.BUDGET_EXCEEDED, null);
        }
        // P1：异步线程默认 ForkJoinPool 无 SecurityContext；在当前线程捕获，lambda 内 set/finally 还原
        final org.springframework.security.core.context.SecurityContext securityContext =
                org.springframework.security.core.context.SecurityContextHolder.getContext();
        final ToolBudget budget = ToolBudgetContext.current();
        java.util.concurrent.Future<com.example.ragagent.manage.admin.recall.dto.RecallResult>
                future;
        try {
            // S1：专用有界 executor（2 worker/队列 8），不占 commonPool；队列满即拒绝
            future = searchKbExecutor.submit(() -> ToolBudgetContext.runWith(budget, () -> {
                org.springframework.security.core.context.SecurityContext previous =
                        org.springframework.security.core.context.SecurityContextHolder
                                .getContext();
                try {
                    org.springframework.security.core.context.SecurityContextHolder
                            .setContext(securityContext);
                    return recallService.recallForTool(ctx.kbId(), queryText, topK, 0.0);
                } finally {
                    org.springframework.security.core.context.SecurityContextHolder
                            .setContext(previous);
                }
            }));
        } catch (java.util.concurrent.RejectedExecutionException e) {
            // 资源饱和按预算拒绝处理（不阻塞 HTTP、不无限排队）
            throw new ToolValidationException(ToolErrorCode.BUDGET_EXCEEDED, null);
        }
        com.example.ragagent.manage.admin.recall.dto.RecallResult recall;
        try {
            recall = future.get(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.TimeoutException e) {
            future.cancel(true);
            throw new ToolValidationException(ToolErrorCode.TIMEOUT, null);
        } catch (InterruptedException e) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            throw new ToolValidationException(ToolErrorCode.TIMEOUT, null);
        } catch (java.util.concurrent.ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof com.example.ragagent.manage.admin.common.BizException biz
                    && (biz.getStatus() == 401 || biz.getStatus() == 403 || biz.getStatus() == 404)) {
                // 权限/可见性：保持 KB_NOT_ALLOWED 语义，不吞成 INTERNAL
                throw new ToolValidationException(ToolErrorCode.KB_NOT_ALLOWED, null);
            }
            if (cause instanceof RuntimeException runtime) {
                throw runtime;
            }
            throw new ToolValidationException(ToolErrorCode.INTERNAL, null);
        }
        List<Map<String, Object>> chunks = new ArrayList<>();
        boolean contentClipped = false;
        for (com.example.ragagent.manage.admin.recall.dto.RecallResult.Hit hit : recall.hits()) {
            if (chunks.size() >= topK) {
                break;
            }
            Map<String, Object> chunk = new LinkedHashMap<>();
            chunk.put("chunkId", hit.chunkId() == null ? null : Long.toString(hit.chunkId()));
            chunk.put("docId", hit.docId() == null ? null : Long.toString(hit.docId()));
            chunk.put("filename", hit.filename());
            chunk.put("seq", hit.chunkSeq());
            chunk.put("score", hit.score());
            String content = hit.content() == null ? "" : hit.content();
            if (content.length() > 1200) {
                content = content.substring(0, 1200);
                contentClipped = true;   // P2：单 chunk 静默截断也必须并进 truncated
            }
            chunk.put("content", content);
            chunks.add(chunk);
        }
        ResultTruncator.LimitedList<Map<String, Object>> limited =
                truncator.limitChars(chunks, Math.max(64, truncator.maxChars() - 200));
        boolean truncated = limited.truncated() || contentClipped
                || limited.values().size() < recall.hits().size();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("chunks", limited.values());
        data.put("returned", limited.values().size());
        data.put("truncated", truncated);
        return ok(ToolRegistry.SEARCH_KB, data, limited.values().size(), 0, truncated);
    }

    // ===== 内部 =====

    /** @param rows 返回对象数（表/行/分组/枚举值）；@param cells 返回值单元格数（仅行类工具） */
    private ToolResult ok(String tool, Map<String, Object> data, int rows, int cells,
                          boolean truncated) {
        int bytes = truncator.chars(data);
        ToolResult.Meta meta = new ToolResult.Meta(rows, cells, bytes, truncated, 0L);
        return ToolResult.ok(tool, data, meta);
    }

    /** search/schema 输出的列元数据（无样例值）。 */
    private static Map<String, Object> columnMeta(String name, String type, String group,
                                                 boolean needsReview) {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("name", name);
        entry.put("type", type);
        if (group != null) {
            entry.put("group", group);
        }
        entry.put("needsReview", needsReview);
        return entry;
    }

    /** 0..max 个列名的数组（去重、保序）。 */
    private static List<String> stringList(Map<String, Object> args, String key, int max) {
        Object raw = args == null ? null : args.get(key);
        if (raw == null) {
            return List.of();
        }
        if (!(raw instanceof List<?> values) || values.size() > Math.max(0, max)) {
            throw ToolValidationException.invalid(key);
        }
        Set<String> out = new LinkedHashSet<>();
        for (Object item : values) {
            if (!(item instanceof String text) || text.isBlank() || text.length() > 128) {
                throw ToolValidationException.invalid(key);
            }
            out.add(text.strip());
        }
        return List.copyOf(out);
    }
}