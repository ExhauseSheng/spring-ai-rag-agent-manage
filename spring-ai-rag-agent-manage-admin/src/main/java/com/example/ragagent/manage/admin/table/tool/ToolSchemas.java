package com.example.ragagent.manage.admin.table.tool;

/**
 * 9 个只读工具的**规范 JSON Schema**（设计 §1，逐字节一致）。
 *
 * <p>这里是唯一真源：Stage1 注册的 tool 定义必须用本类的字符串，而不是让框架从 Java 方法
 * 反射生成（生成结果与设计不一致）。测试用解析后的 JSON 树做相等断言。</p>
 */
public final class ToolSchemas {

    /** 公共 Filter（设计 §1.1）。 */
    public static final String FILTER = "{\"type\":\"object\",\"properties\":{"
            + "\"column\":{\"type\":\"string\",\"minLength\":1,\"maxLength\":128},"
            + "\"op\":{\"type\":\"string\",\"enum\":[\"eq\",\"ne\",\"contains\",\"in\",\"gt\","
            + "\"gte\",\"lt\",\"lte\",\"between\",\"is_null\",\"not_null\"]},"
            + "\"value\":{\"oneOf\":[{\"type\":\"string\"},{\"type\":\"number\"},"
            + "{\"type\":\"boolean\"},{\"type\":\"null\"},"
            + "{\"type\":\"array\",\"items\":{\"type\":\"string\"},\"maxItems\":20},"
            + "{\"type\":\"array\",\"items\":{\"type\":\"number\"},\"maxItems\":20}]}},"
            + "\"required\":[\"column\",\"op\"],\"additionalProperties\":false}";

    /** 公共 tableId / column / columns / filters（拼接用）。 */
    public static final String TABLE_ID = "{\"type\":\"string\",\"pattern\":\"^[0-9]{1,19}$\"}";
    public static final String COLUMN = "{\"type\":\"string\",\"minLength\":1,\"maxLength\":128}";
    public static final String COLUMNS = "{\"type\":\"array\",\"items\":" + COLUMN
            + ",\"minItems\":1,\"maxItems\":20}";
    public static final String FILTERS = "{\"type\":\"array\",\"items\":" + FILTER
            + ",\"maxItems\":5}";

    public static final String SEARCH_TABLES = "{\"type\":\"object\",\"properties\":{"
            + "\"query\":{\"type\":\"string\",\"minLength\":1,\"maxLength\":200},"
            + "\"topK\":{\"type\":\"integer\",\"minimum\":1,\"maximum\":10,\"default\":5}},"
            + "\"required\":[\"query\"],\"additionalProperties\":false}";

    public static final String GET_TABLE_SCHEMA = "{\"type\":\"object\",\"properties\":{"
            + "\"tableId\":" + TABLE_ID + "},"
            + "\"required\":[\"tableId\"],\"additionalProperties\":false}";

    public static final String GET_TABLE_ROWS = "{\"type\":\"object\",\"properties\":{"
            + "\"tableId\":" + TABLE_ID + ",\"columns\":" + COLUMNS + ",\"filters\":" + FILTERS
            + ",\"orderBy\":{\"type\":\"object\",\"properties\":{"
            + "\"column\":" + COLUMN + ","
            + "\"dir\":{\"type\":\"string\",\"enum\":[\"asc\",\"desc\"],\"default\":\"asc\"}},"
            + "\"required\":[\"column\"],\"additionalProperties\":false},"
            + "\"limit\":{\"type\":\"integer\",\"minimum\":1,\"maximum\":50,\"default\":20},"
            + "\"offset\":{\"type\":\"integer\",\"minimum\":0,\"maximum\":1000,\"default\":0}},"
            + "\"required\":[\"tableId\",\"columns\"],\"additionalProperties\":false}";

    public static final String COUNT_TABLE_ROWS = "{\"type\":\"object\",\"properties\":{"
            + "\"tableId\":" + TABLE_ID + ",\"filters\":" + FILTERS + "},"
            + "\"required\":[\"tableId\"],\"additionalProperties\":false}";

    public static final String AGGREGATE_TABLE = "{\"type\":\"object\",\"properties\":{"
            + "\"tableId\":" + TABLE_ID + ","
            + "\"metric\":{\"type\":\"string\",\"enum\":[\"count\",\"sum\",\"avg\",\"min\","
            + "\"max\"]},"
            + "\"column\":" + COLUMN + ",\"filters\":" + FILTERS + ","
            + "\"groupBy\":{\"type\":\"array\",\"items\":" + COLUMN + ",\"maxItems\":2},"
            + "\"limit\":{\"type\":\"integer\",\"minimum\":1,\"maximum\":50,\"default\":20}},"
            + "\"required\":[\"tableId\",\"metric\"],\"additionalProperties\":false}";

    public static final String DISTINCT_VALUES = "{\"type\":\"object\",\"properties\":{"
            + "\"tableId\":" + TABLE_ID + ",\"column\":" + COLUMN + ",\"filters\":" + FILTERS
            + ",\"limit\":{\"type\":\"integer\",\"minimum\":1,\"maximum\":200,\"default\":50}},"
            + "\"required\":[\"tableId\",\"column\"],\"additionalProperties\":false}";

    public static final String LOOKUP_ROW = "{\"type\":\"object\",\"properties\":{"
            + "\"tableId\":" + TABLE_ID + ",\"column\":" + COLUMN + ","
            + "\"value\":{\"oneOf\":[{\"type\":\"string\"},{\"type\":\"number\"},"
            + "{\"type\":\"boolean\"}]},"
            + "\"columns\":" + COLUMNS + ","
            + "\"limit\":{\"type\":\"integer\",\"minimum\":1,\"maximum\":5,\"default\":5}},"
            + "\"required\":[\"tableId\",\"column\",\"value\",\"columns\"],"
            + "\"additionalProperties\":false}";

    public static final String RANK_ROWS = "{\"type\":\"object\",\"properties\":{"
            + "\"tableId\":" + TABLE_ID + ","
            + "\"orderBy\":{\"type\":\"object\",\"properties\":{"
            + "\"column\":" + COLUMN + ","
            + "\"dir\":{\"type\":\"string\",\"enum\":[\"asc\",\"desc\"],\"default\":\"desc\"}},"
            + "\"required\":[\"column\"],\"additionalProperties\":false},"
            + "\"filters\":" + FILTERS + ",\"columns\":" + COLUMNS + ","
            + "\"limit\":{\"type\":\"integer\",\"minimum\":1,\"maximum\":50,\"default\":10}},"
            + "\"required\":[\"tableId\",\"orderBy\",\"columns\"],"
            + "\"additionalProperties\":false}";

    public static final String SEARCH_KB = "{\"type\":\"object\",\"properties\":{"
            + "\"query\":{\"type\":\"string\",\"minLength\":1,\"maxLength\":200},"
            + "\"topK\":{\"type\":\"integer\",\"minimum\":1,\"maximum\":10,\"default\":5}},"
            + "\"required\":[\"query\"],\"additionalProperties\":false}";

    // ===== compact（S2）：只保留类型/必填/tableId pattern/op·metric·dir enum =====

    private static final String FILTER_C = "{\"properties\":{"
            + "\"column\":{\"type\":\"string\"},"
            + "\"op\":{\"type\":\"string\",\"enum\":[\"eq\",\"ne\",\"contains\",\"in\",\"gt\","
            + "\"gte\",\"lt\",\"lte\",\"between\",\"is_null\",\"not_null\"]},"
            + "\"value\":{}},\"required\":[\"column\",\"op\"]}";
    private static final String COLUMNS_C = "{\"type\":\"array\",\"items\":{\"type\":\"string\"}}";
    private static final String FILTERS_C = "{\"type\":\"array\",\"items\":" + FILTER_C + "}";
    private static final String TABLE_ID_C =
            "{\"type\":\"string\",\"pattern\":\"^[0-9]{1,19}$\"}";

    public static final String SEARCH_TABLES_C = "{\"type\":\"object\",\"properties\":{"
            + "\"query\":{\"type\":\"string\"}},"
            + "\"required\":[\"query\"]}";

    public static final String GET_TABLE_SCHEMA_C = "{\"type\":\"object\",\"properties\":{"
            + "\"tableId\":" + TABLE_ID_C + "},"
            + "\"required\":[\"tableId\"]}";

    public static final String GET_TABLE_ROWS_C = "{\"type\":\"object\",\"properties\":{"
            + "\"tableId\":" + TABLE_ID_C + ",\"columns\":" + COLUMNS_C
            + ",\"filters\":" + FILTERS_C + "},"
            + "\"required\":[\"tableId\",\"columns\"]}";

    public static final String COUNT_TABLE_ROWS_C = "{\"type\":\"object\",\"properties\":{"
            + "\"tableId\":" + TABLE_ID_C + ",\"filters\":" + FILTERS_C + "},"
            + "\"required\":[\"tableId\"]}";

    public static final String AGGREGATE_TABLE_C = "{\"type\":\"object\",\"properties\":{"
            + "\"tableId\":" + TABLE_ID_C + ","
            + "\"metric\":{\"type\":\"string\",\"enum\":[\"count\",\"sum\",\"avg\",\"min\","
            + "\"max\"]},"
            + "\"column\":{\"type\":\"string\"},\"filters\":" + FILTERS_C + ","
            + "\"groupBy\":{\"type\":\"array\",\"items\":{\"type\":\"string\"}}},"
            + "\"required\":[\"tableId\",\"metric\"]}";

    public static final String DISTINCT_VALUES_C = "{\"type\":\"object\",\"properties\":{"
            + "\"tableId\":" + TABLE_ID_C + ",\"column\":{\"type\":\"string\"}},"
            + "\"required\":[\"tableId\",\"column\"]}";

    public static final String LOOKUP_ROW_C = "{\"type\":\"object\",\"properties\":{"
            + "\"tableId\":" + TABLE_ID_C + ",\"column\":{\"type\":\"string\"},"
            + "\"value\":{},\"columns\":" + COLUMNS_C + "},"
            + "\"required\":[\"tableId\",\"column\",\"value\",\"columns\"],"
            + "\"additionalProperties\":false}";

    public static final String RANK_ROWS_C = "{\"type\":\"object\",\"properties\":{"
            + "\"tableId\":" + TABLE_ID_C + ","
            + "\"orderBy\":{\"type\":\"object\",\"properties\":{"
            + "\"column\":{\"type\":\"string\"},"
            + "\"dir\":{\"type\":\"string\",\"enum\":[\"asc\",\"desc\"]}},"
            + "\"required\":[\"column\"]},"
            + "\"filters\":" + FILTERS_C + ",\"columns\":" + COLUMNS_C + ","
            + "\"limit\":{\"type\":\"integer\"}},"
            + "\"required\":[\"tableId\",\"orderBy\",\"columns\"],"
            + "\"additionalProperties\":false}";

    public static final String SEARCH_KB_C = "{\"type\":\"object\",\"properties\":{"
            + "\"query\":{\"type\":\"string\"}},"
            + "\"required\":[\"query\"]}";

    /** 按 profile 取该工具的规范 schema。未知工具返回 null。 */
    public static String parametersFor(String tool, SchemaProfile profile) {
        boolean compact = profile == SchemaProfile.COMPACT;
        return switch (tool) {
            case ToolRegistry.SEARCH_TABLES -> compact ? SEARCH_TABLES_C : SEARCH_TABLES;
            case ToolRegistry.GET_TABLE_SCHEMA -> compact ? GET_TABLE_SCHEMA_C
                    : GET_TABLE_SCHEMA;
            case ToolRegistry.GET_TABLE_ROWS -> compact ? GET_TABLE_ROWS_C : GET_TABLE_ROWS;
            case ToolRegistry.COUNT_TABLE_ROWS -> compact ? COUNT_TABLE_ROWS_C
                    : COUNT_TABLE_ROWS;
            case ToolRegistry.AGGREGATE_TABLE -> compact ? AGGREGATE_TABLE_C : AGGREGATE_TABLE;
            case ToolRegistry.DISTINCT_VALUES -> compact ? DISTINCT_VALUES_C : DISTINCT_VALUES;
            case ToolRegistry.LOOKUP_ROW -> compact ? LOOKUP_ROW_C : LOOKUP_ROW;
            case ToolRegistry.RANK_ROWS -> compact ? RANK_ROWS_C : RANK_ROWS;
            case ToolRegistry.SEARCH_KB -> compact ? SEARCH_KB_C : SEARCH_KB;
            default -> null;
        };
    }

    private ToolSchemas() {
    }
}