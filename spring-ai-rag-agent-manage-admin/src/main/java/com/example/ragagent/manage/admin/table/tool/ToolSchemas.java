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

    private ToolSchemas() {
    }
}