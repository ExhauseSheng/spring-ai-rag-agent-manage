package com.example.ragagent.manage.admin.table;

import java.util.List;

/**
 * 一张逻辑表（合并已展开为网格；rows 按 rowIndex 升序，columns 按 colIndex 升序）。
 *
 * @param tableIndex     文档内顺序（0 起、连续）
 * @param caption        表标题（≤500 字）；无则 "表N"
 * @param sourceType     DOCX / MD
 * @param sourceRef      标题链 / 表格来源展示值（≤255）
 * @param sheetName      xlsx sheet 名；本批恒 null
 * @param pageNo         PDF/OCR 预留；本批恒 null
 * @param headerRowCount 表头行数（0=无表头）
 * @param columns        逻辑列
 * @param rows           逻辑行
 * @param confidence     表级置信度 0..1
 * @param warnings       稳定 code
 * @param extractorVersion 见 {@link TableExtractionResult#extractorVersion()}
 */
public record TableBlock(int tableIndex, String caption, SourceType sourceType,
                         String sourceRef, String sheetName, Integer pageNo,
                         int headerRowCount, List<TableColumn> columns, List<TableRow> rows,
                         double confidence, List<String> warnings, String extractorVersion) {

    /** 表来源格式。 */
    public enum SourceType {
        DOCX, XLSX, MD
    }

    /** 逻辑列数（取声明的列与行内最右列号的较大值）。 */
    public int columnCount() {
        int count = columns.size();
        for (TableRow row : rows) {
            for (TableCell cell : row.cells()) {
                count = Math.max(count, cell.colIndex() + 1);
            }
        }
        return count;
    }

    /** 非空单元格数（valueType != EMPTY）。 */
    public int nonEmptyCellCount() {
        int count = 0;
        for (TableRow row : rows) {
            for (TableCell cell : row.cells()) {
                if (cell.valueType() != TableCell.CellType.EMPTY) {
                    count++;
                }
            }
        }
        return count;
    }

    /** 合并区域单元格数（含展开副本）。 */
    public int mergedCellCount() {
        int count = 0;
        for (TableRow row : rows) {
            for (TableCell cell : row.cells()) {
                if (cell.merged()) {
                    count++;
                }
            }
        }
        return count;
    }

    /** 数据行数（不含表头）。 */
    public int dataRowCount() {
        return Math.max(0, rows.size() - headerRowCount);
    }
}