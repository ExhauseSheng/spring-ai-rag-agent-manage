package com.example.ragagent.manage.admin.table.tool;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 工具参数提取 + JSON Schema 的运行时校验（类型/长度/枚举/上限）。
 *
 * <p>只接受 schema 声明过的键；多余键忽略；任何非法值 → {@link ToolErrorCode#INVALID_ARGUMENT}，
 * **不执行任何 SQL**。</p>
 */
public final class ToolArgs {

    private static final Pattern TABLE_ID = Pattern.compile("^[0-9]{1,19}$");
    private static final Pattern COLUMN_NAME = Pattern.compile("^.{1,128}$", Pattern.DOTALL);

    private ToolArgs() {
    }

    /** tableId 必须是非负雪花数字字符串（避免 JS 精度）。 */
    public static long tableId(Map<String, Object> args) {
        Object raw = args == null ? null : args.get("tableId");
        if (!(raw instanceof String text) || !TABLE_ID.matcher(text).matches()) {
            throw ToolValidationException.invalid("tableId");
        }
        try {
            return Long.parseLong(text);
        } catch (NumberFormatException e) {
            throw ToolValidationException.invalid("tableId");
        }
    }

    public static String string(Map<String, Object> args, String key, int min, int max) {
        Object raw = args == null ? null : args.get(key);
        if (!(raw instanceof String text)) {
            throw ToolValidationException.invalid(key);
        }
        String value = text.strip();
        if (value.length() < min || value.length() > max) {
            throw ToolValidationException.invalid(key);
        }
        return value;
    }

    public static Integer intArg(Map<String, Object> args, String key, int min, int max,
                                 Integer defaultValue) {
        Object raw = args == null ? null : args.get(key);
        if (raw == null) {
            return defaultValue;
        }
        int value;
        if (raw instanceof Number number) {
            value = number.intValue();
            if (number.doubleValue() != value) {
                throw ToolValidationException.invalid(key);
            }
        } else if (raw instanceof String text && text.strip().matches("-?\\d{1,9}")) {
            value = Integer.parseInt(text.strip());
        } else {
            throw ToolValidationException.invalid(key);
        }
        if (value < min || value > max) {
            throw ToolValidationException.invalid(key);
        }
        return value;
    }

    /** columns 必填、1..20、每项 1..128。 */
    public static List<String> columns(Map<String, Object> args, int min, int max) {
        Object raw = args == null ? null : args.get("columns");
        if (!(raw instanceof List<?> values) || values.size() < min || values.size() > max) {
            throw ToolValidationException.invalid("columns");
        }
        List<String> out = new ArrayList<>(values.size());
        for (Object item : values) {
            if (!(item instanceof String text) || !COLUMN_NAME.matcher(text.strip()).matches()) {
                throw ToolValidationException.invalid("columns");
            }
            out.add(text.strip());
        }
        return out;
    }

    /** filters：≤5，每项只读 column/op/value（value 可为 null）。 */
    public static List<ToolFilter> filters(Map<String, Object> args, int max) {
        Object raw = args == null ? null : args.get("filters");
        if (raw == null) {
            return List.of();
        }
        if (!(raw instanceof List<?> values) || values.size() > max) {
            throw new ToolValidationException(ToolErrorCode.FILTER_LIMIT, null);
        }
        List<ToolFilter> out = new ArrayList<>(values.size());
        for (Object item : values) {
            if (!(item instanceof Map<?, ?> map)) {
                throw ToolValidationException.invalid("filters");
            }
            Object column = map.get("column");
            Object op = map.get("op");
            if (!(column instanceof String columnText) || columnText.isBlank()
                    || columnText.length() > 128 || !(op instanceof String opText)) {
                throw ToolValidationException.invalid("filters");
            }
            for (Object key : map.keySet()) {
                if (!"column".equals(key) && !"op".equals(key) && !"value".equals(key)) {
                    throw ToolValidationException.invalid("filters");
                }
            }
            out.add(new ToolFilter(columnText, opText, map.get("value")));
        }
        return out;
    }

    /** orderBy：{column, dir(asc|desc)}；dir 默认由调用方给。 */
    public static OrderBy orderBy(Map<String, Object> args, String defaultDir) {
        Object raw = args == null ? null : args.get("orderBy");
        if (!(raw instanceof Map<?, ?> map)) {
            throw ToolValidationException.invalid("orderBy");
        }
        Object column = map.get("column");
        if (!(column instanceof String columnText) || columnText.isBlank()
                || columnText.length() > 128) {
            throw ToolValidationException.invalid("orderBy");
        }
        for (Object key : map.keySet()) {
            if (!"column".equals(key) && !"dir".equals(key)) {
                throw ToolValidationException.invalid("orderBy");
            }
        }
        String dir = defaultDir;
        Object rawDir = map.get("dir");
        if (rawDir != null) {
            if (!(rawDir instanceof String text)
                    || !("asc".equals(text) || "desc".equals(text))) {
                throw ToolValidationException.invalid("orderBy");
            }
            dir = text;
        }
        return new OrderBy(columnText.strip(), dir);
    }

    /** lookup_row.value：只接受 string/number/boolean（不允许数组/对象/null）。 */
    public static Object scalar(Map<String, Object> args, String key) {
        Object raw = args == null ? null : args.get(key);
        if (raw instanceof String || raw instanceof Number || raw instanceof Boolean) {
            return raw;
        }
        throw ToolValidationException.invalid(key);
    }

    /** 排序声明（列名 + asc/desc）。 */
    public record OrderBy(String column, String dir) {
    }

    /** 供测试/排查：固定顺序的 map 构造。 */
    public static Map<String, Object> map(Object... keyValues) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i + 1 < keyValues.length; i += 2) {
            map.put(String.valueOf(keyValues[i]), keyValues[i + 1]);
        }
        return map;
    }
}