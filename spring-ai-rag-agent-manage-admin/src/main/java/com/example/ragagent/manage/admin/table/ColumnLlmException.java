package com.example.ragagent.manage.admin.table;

/** A5 LLM 兜底失败（稳定码，不含上游消息；上游可能回显表头/样例）。 */
public class ColumnLlmException extends RuntimeException {

    private final String code;

    public ColumnLlmException(String code, Throwable cause) {
        super(code, cause);
        this.code = code;
    }

    public ColumnLlmException(String code) {
        super(code);
        this.code = code;
    }

    public String code() {
        return code;
    }
}