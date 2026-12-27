package com.example.ragagent.manage.admin.table.tool;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 统一工具输出（设计 §1.1）：成功 data+meta，失败稳定 errorCode+短句。
 *
 * <p>序列化成 JSON 时字段固定为 {@code tool/ok/data/meta/errorCode/message}；
 * 工具结果里的行值只在 {@code data}，**绝不进日志/trace**。</p>
 */
public record ToolResult(String tool, boolean ok, Map<String, Object> data,
                         Meta meta, ToolErrorCode errorCode, String message) {

    /** 结果元数据（只含计数/字节/截断/耗时）。 */
    public record Meta(int rows, int cells, int bytes, boolean truncated, long elapsedMs) {
        public static Meta empty() {
            return new Meta(0, 0, 0, false, 0L);
        }

        public Meta withElapsed(long millis) {
            return new Meta(rows, cells, bytes, truncated, millis);
        }
    }

    public static ToolResult ok(String tool, Map<String, Object> data, Meta meta) {
        return new ToolResult(tool, true, data == null ? Map.of() : data,
                meta == null ? Meta.empty() : meta, null, null);
    }

    public static ToolResult error(String tool, ToolErrorCode code) {
        return error(tool, code, code == null ? null : code.defaultMessage());
    }

    public static ToolResult error(String tool, ToolErrorCode code, String message) {
        return new ToolResult(tool, false, Map.of(), Meta.empty(), code,
                message == null ? (code == null ? "内部错误" : code.defaultMessage()) : message);
    }

    /** 供 JSON 序列化/测试：固定字段顺序。 */
    public Map<String, Object> toMap() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("tool", tool);
        out.put("ok", ok);
        if (ok) {
            out.put("data", data);
            Map<String, Object> metaMap = new LinkedHashMap<>();
            metaMap.put("rows", meta.rows());
            metaMap.put("cells", meta.cells());
            metaMap.put("bytes", meta.bytes());
            metaMap.put("truncated", meta.truncated());
            metaMap.put("elapsedMs", meta.elapsedMs());
            out.put("meta", metaMap);
        } else {
            out.put("errorCode", errorCode == null ? "INTERNAL" : errorCode.name());
            out.put("message", message == null ? "内部错误" : message);
        }
        return out;
    }
}