package com.example.ragagent.manage.admin.table.tool;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

/**
 * 9 只工具的 Spring AI {@code @Tool} 表面（B1 骨架：参数校验 + 调度 + 统一 JSON）。
 *
 * <p>**规范 schema 在 {@link ToolSchemas}**，本类方法的反射 schema 不是契约来源；Stage1 注册
 * 必须用 {@link ToolSpec#parametersJson()}。kbId/userId/sessionId 由服务端经
 * {@link ToolContext}（Spring AI 注入，全限定名）传入，**不出现在工具参数里**。</p>
 */
@Component
public class TableTools {

    /** Spring AI ToolContext 里的服务端上下文字段名。 */
    public static final String CTX_KB_ID = "kbId";
    public static final String CTX_USER_ID = "userId";
    public static final String CTX_SESSION_ID = "sessionId";

    private final ToolDispatcher dispatcher;

    public TableTools(ToolDispatcher dispatcher) {
        this.dispatcher = dispatcher;
    }

    @Tool(name = ToolRegistry.SEARCH_TABLES,
            description = "在当前知识库按语义/标题/列名搜索可查询的表格。只返回元数据，不含行值。")
    public String searchTables(
            @ToolParam(description = "检索词，1-200 字") String query,
            @ToolParam(description = "返回表数量 1-10，默认 5", required = false) Integer topK,
            org.springframework.ai.chat.model.ToolContext toolContext) {
        Map<String, Object> args = ToolArgs.map("query", query);
        putIfNotNull(args, "topK", topK);
        return dispatch(ToolRegistry.SEARCH_TABLES, args, toolContext);
    }

    @Tool(name = ToolRegistry.GET_TABLE_SCHEMA,
            description = "读取一张表的列定义（名称、类型、语义组、是否需要人工确认）；不返回行值。")
    public String getTableSchema(
            @ToolParam(description = "表格 id（雪花数字字符串）") String tableId,
            org.springframework.ai.chat.model.ToolContext toolContext) {
        return dispatch(ToolRegistry.GET_TABLE_SCHEMA,
                ToolArgs.map("tableId", tableId), toolContext);
    }

    @Tool(name = ToolRegistry.GET_TABLE_ROWS,
            description = "读取表格的指定列/命中行（真实值）；必须显式指定最小列集合。")
    public String getTableRows(
            @ToolParam(description = "表格 id") String tableId,
            @ToolParam(description = "返回列名，1-20 个") List<String> columns,
            @ToolParam(description = "筛选条件，最多 5 个，AND 组合", required = false)
            List<Map<String, Object>> filters,
            @ToolParam(description = "排序 {column,dir}", required = false)
            Map<String, Object> orderBy,
            @ToolParam(description = "返回行数 1-50，默认 20", required = false) Integer limit,
            @ToolParam(description = "偏移 0-1000，默认 0", required = false) Integer offset,
            org.springframework.ai.chat.model.ToolContext toolContext) {
        Map<String, Object> args = ToolArgs.map("tableId", tableId, "columns", columns);
        putIfNotNull(args, "filters", filters);
        putIfNotNull(args, "orderBy", orderBy);
        putIfNotNull(args, "limit", limit);
        putIfNotNull(args, "offset", offset);
        return dispatch(ToolRegistry.GET_TABLE_ROWS, args, toolContext);
    }

    @Tool(name = ToolRegistry.COUNT_TABLE_ROWS,
            description = "统计表格满足过滤条件的行数（不返回行值）。")
    public String countTableRows(
            @ToolParam(description = "表格 id") String tableId,
            @ToolParam(description = "筛选条件，最多 5 个，AND 组合", required = false)
            List<Map<String, Object>> filters,
            org.springframework.ai.chat.model.ToolContext toolContext) {
        Map<String, Object> args = ToolArgs.map("tableId", tableId);
        putIfNotNull(args, "filters", filters);
        return dispatch(ToolRegistry.COUNT_TABLE_ROWS, args, toolContext);
    }

    @Tool(name = ToolRegistry.AGGREGATE_TABLE,
            description = "按 0-2 列分组做 count/sum/avg/min/max 聚合；只对可用列。")
    public String aggregateTable(
            @ToolParam(description = "表格 id") String tableId,
            @ToolParam(description = "聚合方式 count/sum/avg/min/max") String metric,
            @ToolParam(description = "sum/avg/min/max 的目标列；count 可省略", required = false)
            String column,
            @ToolParam(description = "筛选条件，最多 5 个", required = false)
            List<Map<String, Object>> filters,
            @ToolParam(description = "分组列，最多 2 个", required = false) List<String> groupBy,
            @ToolParam(description = "返回分组数 1-50，默认 20", required = false) Integer limit,
            org.springframework.ai.chat.model.ToolContext toolContext) {
        Map<String, Object> args = ToolArgs.map("tableId", tableId, "metric", metric);
        putIfNotNull(args, "column", column);
        putIfNotNull(args, "filters", filters);
        putIfNotNull(args, "groupBy", groupBy);
        putIfNotNull(args, "limit", limit);
        return dispatch(ToolRegistry.AGGREGATE_TABLE, args, toolContext);
    }

    @Tool(name = ToolRegistry.DISTINCT_VALUES,
            description = "读取某列去重值（最多 200 个）；真实值，最小必要。")
    public String distinctValues(
            @ToolParam(description = "表格 id") String tableId,
            @ToolParam(description = "列名") String column,
            @ToolParam(description = "筛选条件，最多 5 个", required = false)
            List<Map<String, Object>> filters,
            @ToolParam(description = "返回去重值数 1-200，默认 50", required = false) Integer limit,
            org.springframework.ai.chat.model.ToolContext toolContext) {
        Map<String, Object> args = ToolArgs.map("tableId", tableId, "column", column);
        putIfNotNull(args, "filters", filters);
        putIfNotNull(args, "limit", limit);
        return dispatch(ToolRegistry.DISTINCT_VALUES, args, toolContext);
    }

    @Tool(name = ToolRegistry.LOOKUP_ROW,
            description = "按某列精确值查行（如学号=003）；必须显式指定返回列。")
    public String lookupRow(
            @ToolParam(description = "表格 id") String tableId,
            @ToolParam(description = "精确匹配的列名") String column,
            @ToolParam(description = "精确匹配值（字符串/数字/布尔）") Object value,
            @ToolParam(description = "返回列名，1-20 个") List<String> columns,
            @ToolParam(description = "返回行数 1-5，默认 5", required = false) Integer limit,
            org.springframework.ai.chat.model.ToolContext toolContext) {
        Map<String, Object> args = ToolArgs.map("tableId", tableId, "column", column,
                "value", value, "columns", columns);
        putIfNotNull(args, "limit", limit);
        return dispatch(ToolRegistry.LOOKUP_ROW, args, toolContext);
    }

    @Tool(name = ToolRegistry.RANK_ROWS,
            description = "按某列排序取前/后 N 行（如金额最高）；必须显式指定返回列。")
    public String rankRows(
            @ToolParam(description = "表格 id") String tableId,
            @ToolParam(description = "排序 {column,dir(asc|desc)}") Map<String, Object> orderBy,
            @ToolParam(description = "返回列名，1-20 个") List<String> columns,
            @ToolParam(description = "筛选条件，最多 5 个", required = false)
            List<Map<String, Object>> filters,
            @ToolParam(description = "返回行数 1-50，默认 10", required = false) Integer limit,
            org.springframework.ai.chat.model.ToolContext toolContext) {
        Map<String, Object> args = ToolArgs.map("tableId", tableId, "orderBy", orderBy,
                "columns", columns);
        putIfNotNull(args, "filters", filters);
        putIfNotNull(args, "limit", limit);
        return dispatch(ToolRegistry.RANK_ROWS, args, toolContext);
    }

    @Tool(name = ToolRegistry.SEARCH_KB,
            description = "在当前知识库检索文本分段（原有 RAG 检索，只读）；独立开关。")
    public String searchKb(
            @ToolParam(description = "检索词，1-200 字") String query,
            @ToolParam(description = "返回片段数 1-10，默认 5", required = false) Integer topK,
            org.springframework.ai.chat.model.ToolContext toolContext) {
        Map<String, Object> args = ToolArgs.map("query", query);
        putIfNotNull(args, "topK", topK);
        return dispatch(ToolRegistry.SEARCH_KB, args, toolContext);
    }

    private String dispatch(String toolName, Map<String, Object> args,
                            org.springframework.ai.chat.model.ToolContext springContext) {
        ToolResult result = dispatcher.execute(toolName, args, toContext(springContext));
        return dispatcher.toJson(toolName, result);
    }

    /** 只读取服务端注入的 kbId/userId/sessionId；缺失 kbId 时 dispatcher 会按 KB_NOT_ALLOWED 拒绝。 */
    static ToolContext toContext(org.springframework.ai.chat.model.ToolContext springContext) {
        Map<String, Object> values = springContext == null ? Map.of() : springContext.getContext();
        Long kbId = asLong(values.get(CTX_KB_ID));
        Long userId = asLong(values.get(CTX_USER_ID));
        Object session = values.get(CTX_SESSION_ID);
        return new ToolContext(kbId, userId, session == null ? null : String.valueOf(session));
    }

    private static Long asLong(Object value) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        if (value instanceof String text && text.strip().matches("[0-9]{1,19}")) {
            return Long.valueOf(text.strip());
        }
        return null;
    }

    private static void putIfNotNull(Map<String, Object> args, String key, Object value) {
        if (value != null) {
            args.put(key, value);
        }
    }

    /** 供测试：参数 map 的不可变副本（防止调用方改）。 */
    static Map<String, Object> copy(Map<String, Object> args) {
        return new LinkedHashMap<>(args);
    }
}