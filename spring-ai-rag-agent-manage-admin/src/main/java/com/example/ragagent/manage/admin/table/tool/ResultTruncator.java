package com.example.ragagent.manage.admin.table.tool;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Component;

import tools.jackson.databind.ObjectMapper;

/**
 * 结果截断/预算（设计 §3.4）：行/单元格/字符三重上限，超限**返回部分 + truncated=true**，
 * 不报错、不整表导出。字符上限按序列化后的 JSON 长度计算（与 Stage2 拼 prompt 的口径一致）。
 */
@Component
public class ResultTruncator {

    private final TableToolProperties props;
    private final ObjectMapper objectMapper;

    public ResultTruncator(TableToolProperties props, ObjectMapper objectMapper) {
        this.props = props;
        this.objectMapper = objectMapper;
    }

    /** 截断后的行集：rows 已裁剪，cells = 行×列（实际产生的单元格数），bytes = 估计 JSON 字节。 */
    public record LimitedRows(List<Map<String, Object>> rows, int cells, int bytes,
                              boolean truncated) {
    }

    /**
     * @param rows    完整行（每行含 rowIndex/sourceRowNo/values）
     * @param columns 列数（用于 max-cells 与字符预算）
     */
    public LimitedRows limitRows(List<Map<String, Object>> rows, int columns) {
        int maxRows = Math.max(1, props.getMaxRows());
        int maxCells = Math.max(1, props.getMaxCells());
        int maxChars = Math.max(256, props.getMaxResultChars());
        List<Map<String, Object>> limited = new ArrayList<>(Math.min(rows.size(), maxRows));
        int cells = 0;
        boolean truncated = false;
        for (Map<String, Object> row : rows) {
            if (limited.size() >= maxRows) {
                truncated = true;
                break;
            }
            if (cells + columns > maxCells) {
                truncated = true;
                break;
            }
            if (charsOf(limited, row) > maxChars) {
                truncated = true;
                break;
            }
            limited.add(row);
            cells += columns;
        }
        return new LimitedRows(List.copyOf(limited), cells, charsOf(limited), truncated);
    }

    /** 列表截断（distinct/aggregate groups）：返回前 limit 个并标记是否截断。 */
    public <T> LimitedList<T> limitList(List<T> values, int limit) {
        int max = Math.max(0, limit);
        if (values.size() <= max) {
            return new LimitedList<>(List.copyOf(values), false);
        }
        return new LimitedList<>(List.copyOf(values.subList(0, max)), true);
    }

    public record LimitedList<T>(List<T> values, boolean truncated) {
    }

    /** 按 max-result-chars 裁剪列表（distinct 长文本兜底）；超限去掉尾部并标记。 */
    public <T> LimitedList<T> limitChars(List<T> values) {
        return limitChars(values, Math.max(256, props.getMaxResultChars()));
    }

    /**
     * 指定字符预算的列表裁剪（嵌套数组用：父数组给子数组分配份额，避免「每层都塞满上限 → 父层超限」）。
     */
    public <T> LimitedList<T> limitChars(List<T> values, int maxChars) {
        int budget = Math.max(64, maxChars);
        int end = values.size();
        boolean truncated = false;
        while (end > 0 && charsOf((Object) values.subList(0, end)) > budget) {
            end--;
            truncated = true;
        }
        return new LimitedList<>(List.copyOf(values.subList(0, end)), truncated);
    }

    /** 当前 max-result-chars（供嵌套预算计算）。 */
    public int maxChars() {
        return Math.max(256, props.getMaxResultChars());
    }

    /** 单个工具结果体积（序列化字符数）。 */
    public int chars(Object value) {
        return charsOf(value);
    }

    private int charsOf(Object value) {
        try {
            return objectMapper.writeValueAsString(value).length();
        } catch (Exception e) {
            return Integer.MAX_VALUE;   // 序列化失败 → 按超限处理，绝不放大预算
        }
    }

    private int charsOfRows(List<Map<String, Object>> rows) {
        return charsOf((Object) rows);
    }

    private int charsOf(List<Map<String, Object>> limited, Map<String, Object> next) {
        List<Map<String, Object>> probe = new ArrayList<>(limited.size() + 1);
        probe.addAll(limited);
        probe.add(next);
        return charsOfRows(probe);
    }
}