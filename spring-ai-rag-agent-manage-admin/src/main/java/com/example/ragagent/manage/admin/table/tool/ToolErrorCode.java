package com.example.ragagent.manage.admin.table.tool;

/**
 * 工具错误码（稳定、可枚举、绝不携带行值/SQL/上游消息）。
 *
 * <p>与设计 §1.1 完全一致；日志只记 code，不记 message。</p>
 */
public enum ToolErrorCode {
    INVALID_ARGUMENT,
    TOOL_DISABLED,
    TOOL_NOT_ALLOWED,
    KB_NOT_ALLOWED,
    KB_NO_TABLES,
    TABLE_NOT_FOUND,
    TABLE_NOT_USABLE,
    COLUMN_NOT_FOUND,
    COLUMN_AMBIGUOUS,
    COLUMN_NOT_USABLE,
    TYPE_MISMATCH,
    FILTER_LIMIT,
    LIMIT_EXCEEDED,
    BUDGET_EXCEEDED,
    TIMEOUT,
    INTERNAL;

    /** 用户可读短句（不含值/列内容/上游信息）。 */
    public String defaultMessage() {
        return switch (this) {
            case INVALID_ARGUMENT -> "参数不合法";
            case TOOL_DISABLED -> "工具未启用";
            case TOOL_NOT_ALLOWED -> "工具不可用";
            case KB_NOT_ALLOWED -> "当前知识库不允许使用工具";
            case KB_NO_TABLES -> "当前知识库没有可查询的表格";
            case TABLE_NOT_FOUND -> "表格不存在或不属于当前知识库";
            case TABLE_NOT_USABLE -> "表格不可查询";
            case COLUMN_NOT_FOUND -> "列不存在";
            case COLUMN_AMBIGUOUS -> "列名有歧义，请指定唯一列";
            case COLUMN_NOT_USABLE -> "该列需要人工确认，暂不可用于查询";
            case TYPE_MISMATCH -> "筛选值与列类型不匹配";
            case FILTER_LIMIT -> "筛选条件过多";
            case LIMIT_EXCEEDED -> "偏移量超过上限";
            case BUDGET_EXCEEDED -> "工具调用预算已用完";
            case TIMEOUT -> "查询超时";
            case INTERNAL -> "内部错误";
        };
    }
}