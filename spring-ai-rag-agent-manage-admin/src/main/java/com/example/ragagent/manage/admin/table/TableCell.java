package com.example.ragagent.manage.admin.table;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 逻辑网格上的一个单元格（合并区域已展开；每个逻辑位置一条）。
 *
 * @param rowIndex      逻辑行号
 * @param colIndex      逻辑列号
 * @param sourceRowNo   原始行号（可选）
 * @param sourceColNo   原始列号（可选）
 * @param valueText     显示值（换行已归一；≤ max-cell-chars）
 * @param rawText       原始显示值（诊断用，≤1000）
 * @param valueType     TEXT/NUMBER/MONEY/DATE/DATETIME/BOOL/EMPTY/ERROR
 * @param valueNum      数值/金额（可解析时）
 * @param valueDate     日期/时间（按配置时区）
 * @param valueEpochMs  日期/时间的 epoch 毫秒
 * @param merged        是否属于合并区域（含 origin）
 * @param mergeOriginRow 合并 origin 行（非合并为 -1）
 * @param mergeOriginCol 合并 origin 列（非合并为 -1）
 * @param mergeRowSpan  纵向跨度（≥1）
 * @param mergeColSpan  横向跨度（≥1）
 * @param confidence    单元格置信度
 * @param warnings      稳定 code
 */
public record TableCell(int rowIndex, int colIndex, Integer sourceRowNo, Integer sourceColNo,
                        String valueText, String rawText, CellType valueType,
                        BigDecimal valueNum, LocalDateTime valueDate, Long valueEpochMs,
                        boolean merged, int mergeOriginRow, int mergeOriginCol,
                        int mergeRowSpan, int mergeColSpan, double confidence,
                        List<String> warnings) {

    /** 单元格值类型。 */
    public enum CellType {
        TEXT, NUMBER, MONEY, DATE, DATETIME, BOOL, EMPTY, ERROR
    }

    /** 空占位（无值、不参与非空计数、默认不落库）。 */
    public static TableCell empty(int rowIndex, int colIndex) {
        return new TableCell(rowIndex, colIndex, null, null, null, null,
                CellType.EMPTY, null, null, null, false, -1, -1, 1, 1, 0.0, List.of());
    }

    /** 文本单元格。 */
    public static TableCell text(int rowIndex, int colIndex, String value,
                                 Integer sourceRowNo, Integer sourceColNo) {
        return new TableCell(rowIndex, colIndex, sourceRowNo, sourceColNo, value, value,
                CellType.TEXT, null, null, null, false, -1, -1, 1, 1, 0.5, List.of());
    }

    /** 带合并信息的副本（保留自身逻辑位置；横向展开请用 {@link #withPositionAndMerge}）。 */
    public TableCell withMerge(int originRow, int originCol, int rowSpan, int colSpan) {
        return new TableCell(rowIndex, colIndex, sourceRowNo, sourceColNo, valueText, rawText,
                valueType, valueNum, valueDate, valueEpochMs, true, originRow, originCol,
                rowSpan, colSpan, confidence, warnings);
    }

    /**
     * 合并副本落到**新的逻辑位置**（H1 定论）：每个网格位置必须有自己的 rowIndex/colIndex，
     * 否则一行内出现重复列号 → `uk_row_col` 冲突 → 整篇表落库回滚。
     * origin 只放 {@code mergeOriginRow/Col}，span 是整块跨度。
     */
    public TableCell withPositionAndMerge(int newRowIndex, int newColIndex, int originRow,
                                          int originCol, int rowSpan, int colSpan) {
        return new TableCell(newRowIndex, newColIndex, sourceRowNo, sourceColNo, valueText,
                rawText, valueType, valueNum, valueDate, valueEpochMs, true, originRow, originCol,
                rowSpan, colSpan, confidence, warnings);
    }

    /** 带 warnings 的副本。 */
    public TableCell withWarnings(List<String> newWarnings) {
        return new TableCell(rowIndex, colIndex, sourceRowNo, sourceColNo, valueText, rawText,
                valueType, valueNum, valueDate, valueEpochMs, merged, mergeOriginRow,
                mergeOriginCol, mergeRowSpan, mergeColSpan, confidence, newWarnings);
    }

    /** 消费行（HIGHEST 合并副本）后，后续行用它填纵向合并位置。 */
    public TableCell copyToRow(int newRowIndex, int newSourceRowNo) {
        return new TableCell(newRowIndex, colIndex, newSourceRowNo, sourceColNo, valueText,
                rawText, valueType, valueNum, valueDate, valueEpochMs, true, mergeOriginRow,
                mergeOriginCol, mergeRowSpan, mergeColSpan, confidence, warnings);
    }
}