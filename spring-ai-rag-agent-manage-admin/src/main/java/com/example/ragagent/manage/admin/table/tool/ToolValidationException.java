package com.example.ragagent.manage.admin.table.tool;

/** 参数/权限/上限类失败（携带稳定错误码；message 不含参数值）。 */
public class ToolValidationException extends RuntimeException {

    private final ToolErrorCode code;

    public ToolValidationException(ToolErrorCode code, String message) {
        super(message == null ? code.defaultMessage() : message);
        this.code = code;
    }

    public ToolErrorCode code() {
        return code;
    }

    public static ToolValidationException invalid(String field) {
        return new ToolValidationException(ToolErrorCode.INVALID_ARGUMENT, "参数不合法：" + field);
    }
}