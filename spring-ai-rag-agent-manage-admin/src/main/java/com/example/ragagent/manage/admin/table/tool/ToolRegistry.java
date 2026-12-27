package com.example.ragagent.manage.admin.table.tool;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Component;

/**
 * 工具注册表（设计 §1）：8 张表工具常驻，{@code search_kb} 只由独立开关决定是否注册。
 *
 * <p>注册表本身**不做权限判断**（那在 {@link ToolDispatcher}）：它只回答“这个开关组合下
 * 有哪些工具、schema 是什么”。</p>
 */
@Component
public class ToolRegistry {

    public static final String SEARCH_TABLES = "search_tables";
    public static final String GET_TABLE_SCHEMA = "get_table_schema";
    public static final String GET_TABLE_ROWS = "get_table_rows";
    public static final String COUNT_TABLE_ROWS = "count_table_rows";
    public static final String AGGREGATE_TABLE = "aggregate_table";
    public static final String DISTINCT_VALUES = "distinct_values";
    public static final String LOOKUP_ROW = "lookup_row";
    public static final String RANK_ROWS = "rank_rows";
    public static final String SEARCH_KB = "search_kb";

    /**
     * search_kb 的「已实现」闸门：B1 只冻结 schema，B6 落地实现后才置 true。
     * 在此之前即使独立开关打开也不注册（Stage1 看不到该工具，不会反复试错消耗预算）。
     */
    private static final boolean SEARCH_KB_IMPLEMENTED = false;

    private final TableToolProperties props;
    private final Map<String, ToolSpec> tableTools;

    public ToolRegistry(TableToolProperties props) {
        this.props = props;
        Map<String, ToolSpec> specs = new LinkedHashMap<>();
        put(specs, new ToolSpec(SEARCH_TABLES,
                "在当前知识库按语义/标题/列名搜索可查询的表格。只返回元数据，不含行值。",
                ToolSchemas.SEARCH_TABLES));
        put(specs, new ToolSpec(GET_TABLE_SCHEMA,
                "读取一张表的列定义（名称、类型、语义组、是否需要人工确认）；不返回行值。",
                ToolSchemas.GET_TABLE_SCHEMA));
        put(specs, new ToolSpec(GET_TABLE_ROWS,
                "读取表格的指定列/命中行（真实值）；必须显式指定最小列集合。",
                ToolSchemas.GET_TABLE_ROWS));
        put(specs, new ToolSpec(COUNT_TABLE_ROWS,
                "统计表格满足过滤条件的行数（不返回行值）。",
                ToolSchemas.COUNT_TABLE_ROWS));
        put(specs, new ToolSpec(AGGREGATE_TABLE,
                "按 0-2 列分组做 count/sum/avg/min/max 聚合；只对可用列。",
                ToolSchemas.AGGREGATE_TABLE));
        put(specs, new ToolSpec(DISTINCT_VALUES,
                "读取某列去重值（最多 200 个）；真实值，最小必要。",
                ToolSchemas.DISTINCT_VALUES));
        put(specs, new ToolSpec(LOOKUP_ROW,
                "按某列精确值查行（如学号=003）；必须显式指定返回列。",
                ToolSchemas.LOOKUP_ROW));
        put(specs, new ToolSpec(RANK_ROWS,
                "按某列排序取前/后 N 行（如金额最高）；必须显式指定返回列。",
                ToolSchemas.RANK_ROWS));
        this.tableTools = java.util.Collections.unmodifiableMap(specs);
    }

    private static void put(Map<String, ToolSpec> specs, ToolSpec spec) {
        specs.put(spec.name(), spec);
    }

    /** 当前开关下可见的工具（search_kb 依赖独立开关）。顺序稳定：8 张表工具 → search_kb。 */
    public List<ToolSpec> specs() {
        List<ToolSpec> out = new ArrayList<>(tableTools.values());
        if (SEARCH_KB_IMPLEMENTED && props.isSearchKbEnabled()) {
            out.add(new ToolSpec(SEARCH_KB,
                    "在当前知识库检索文本分段（原有 RAG 检索，只读）；独立开关。",
                    ToolSchemas.SEARCH_KB));
        }
        return List.copyOf(out);
    }

    /** 当前开关下是否注册了该工具（未知名字也返回 false）。 */
    public boolean isRegistered(String name) {
        if (name == null) {
            return false;
        }
        if (tableTools.containsKey(name)) {
            return true;
        }
        return SEARCH_KB_IMPLEMENTED && SEARCH_KB.equals(name) && props.isSearchKbEnabled();
    }

    /** 注册信息；未注册返回 null。 */
    public ToolSpec spec(String name) {
        if (!isRegistered(name)) {
            return null;
        }
        if (SEARCH_KB.equals(name)) {
            return new ToolSpec(SEARCH_KB,
                    "在当前知识库检索文本分段（原有 RAG 检索，只读）；独立开关。",
                    ToolSchemas.SEARCH_KB);
        }
        return tableTools.get(name);
    }

    public List<String> names() {
        List<String> names = new ArrayList<>(tableTools.size() + 1);
        for (ToolSpec spec : specs()) {
            names.add(spec.name());
        }
        return names;
    }
}