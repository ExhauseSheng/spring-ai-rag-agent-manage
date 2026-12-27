package com.example.ragagent.manage.admin.table;

import java.util.List;

/**
 * 逻辑行（0 起；含表头/数据）。
 *
 * @param rowIndex    逻辑行号（0 起）
 * @param sourceRowNo 原始行号（md/docx 文档内行号）；未知为 null
 * @param rowType     HEADER/GROUP/DATA/TOTAL/FOOTER
 * @param cells       本行单元格（可含空占位；按 colIndex 升序）
 * @param cellCount   本行非空单元格数
 * @param confidence  行级置信度
 * @param warnings    稳定 code
 */
public record TableRow(int rowIndex, Integer sourceRowNo, RowType rowType,
                       List<TableCell> cells, int cellCount, double confidence,
                       List<String> warnings) {

    /** 行语义类型。 */
    public enum RowType {
        HEADER, GROUP, DATA, TOTAL, FOOTER
    }
}