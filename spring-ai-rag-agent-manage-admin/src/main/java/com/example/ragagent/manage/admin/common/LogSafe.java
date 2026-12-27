package com.example.ragagent.manage.admin.common;

import java.util.regex.Pattern;

/**
 * 日志安全工具（CWE-117 日志注入 / CWE-532 敏感信息入日志）。
 *
 * <p><b>只记稳定原因码 + 异常类名，绝不读 {@code t.getMessage()}</b>：上游消息可能把用户查询
 * 明文/URL 编码/JSON 转义/截断后回显，任何基于「字面替换 secret」的脱敏都会漏（parser
 * differential）。代价是排障信息变少——可接受：调用点都是降级/回退路径，稳定码足以定位。</p>
 *
 * <p>仍保留：单行保证（换行/控制字符中和）与 200 字符上限（防御性，码与类名本就短）。</p>
 */
public final class LogSafe {

    /** 子查询检索异常（回退原 query）。 */
    public static final String SUB_QUERY_FAILED = "sub_query_failed";
    /** hybrid 检索失败降级纯向量。 */
    public static final String HYBRID_UNAVAILABLE = "hybrid_unavailable";
    /** 纯向量检索失败。 */
    public static final String VECTOR_SEARCH_FAILED = "vector_search_failed";
    /** 检索 trace 写入失败。 */
    public static final String TRACE_WRITE_FAILED = "trace_write_failed";
    /** 查询改写失败（回退原 query）。 */
    public static final String REWRITE_FAILED = "rewrite_failed";
    /** 表格抽取失败（表格旁路，文档仍 SUCCESS）。 */
    public static final String TABLE_EXTRACT_FAILED = "table_extract_failed";
    /** 表格落库失败（回滚后保留旧表，文档仍 SUCCESS）。 */
    public static final String TABLE_PERSIST_FAILED = "table_persist_failed";
    /** 表卡片构建/索引失败（不影响文档/表状态）。 */
    public static final String TABLE_CARD_FAILED = "table_card_failed";
    /** 工具执行失败（B 批；只记类名，不记参数/结果）。 */
    public static final String TOOL_CALL_FAILED = "tool_call_failed";
    /** 表检索失败（回落 DB 精确路；只记原因码）。 */
    public static final String TABLE_SEARCH_FAILED = "table_search_failed";

    /** 日志里原因字段的最大长度。 */
    static final int MAX_REASON_CHARS = 200;

    private static final Pattern LINE_BREAK = Pattern.compile("\\R");
    private static final Pattern CONTROL_CHARS = Pattern.compile("[\\p{Cntrl}&&[^\\t]]");

    private LogSafe() {
    }

    /**
     * 生成可安全落盘的异常原因：{@code code:ExceptionSimpleName}。
     *
     * @param code 稳定原因码（必须来自常量，不得拼用户输入）
     * @param t    异常（只取类名；**不读 message**）
     */
    public static String reason(String code, Throwable t) {
        String safeCode = code == null ? "unknown" : code;
        String className = t == null ? "null" : t.getClass().getSimpleName();
        String text = safeCode + ":" + className;
        text = LINE_BREAK.matcher(text).replaceAll(" ");
        text = CONTROL_CHARS.matcher(text).replaceAll("");
        text = text.strip();
        return text.length() <= MAX_REASON_CHARS ? text : text.substring(0, MAX_REASON_CHARS);
    }
}