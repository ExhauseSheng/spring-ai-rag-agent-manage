package com.example.ragagent.manage.admin.table.tool;

import java.util.Locale;

/**
 * 工具 schema 档位（S2）：`full` = B6 原契约；`compact` = 最小校验版（保留 type/required/tableId pattern/
 * op/metric/dir enum，去掉 min/max/default/长度与 value.oneOf）。运行时校验不降级。
 */
public enum SchemaProfile {

    FULL,
    COMPACT;

    public static SchemaProfile from(String value) {
        if (value == null || value.isBlank()) {
            return COMPACT;
        }
        String normalized = value.strip().toUpperCase(Locale.ROOT);
        return "FULL".equals(normalized) ? FULL : COMPACT;
    }

    public String wire() {
        return name().toLowerCase(Locale.ROOT);
    }
}