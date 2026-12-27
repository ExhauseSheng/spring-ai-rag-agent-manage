package com.example.ragagent.manage.admin.table;

/**
 * 文档级提取结果。
 *
 * @param tables            逻辑表（已按 tableIndex 升序）
 * @param status            NONE（无表）/EXTRACTED/PARTIAL（部分表被丢弃）/FAILED/UNSUPPORTED
 * @param warnings          稳定 warning code（不含原文）
 * @param totalCells        非空单元格总数
 * @param totalMergedCells  属于合并区域的单元格总数
 * @param extractorVersion  如 poi-6.0.0-docx-1 / md-1；未支持时为空串
 */
public record TableExtractionResult(java.util.List<TableBlock> tables, Status status,
                                    java.util.List<String> warnings,
                                    int totalCells, int totalMergedCells,
                                    String extractorVersion) {

    /** 文档级表格状态（与 document.table_extract_status 对齐）。 */
    public enum Status {
        NONE, EXTRACTED, PARTIAL, FAILED, UNSUPPORTED
    }

    /** 无表：合法但空。 */
    public static TableExtractionResult none(String version) {
        return new TableExtractionResult(java.util.List.of(), Status.NONE,
                java.util.List.of(), 0, 0, version);
    }

    /** 格式不支持（xls/xlsm/pdf/ocr…）：不写表、不报错。 */
    public static TableExtractionResult unsupported(String version) {
        return new TableExtractionResult(java.util.List.of(), Status.UNSUPPORTED,
                java.util.List.of("UNSUPPORTED_FORMAT"), 0, 0, version);
    }

    /** 整档失败：走 FAILED，但文档仍 SUCCESS（由调用方保证）。 */
    public static TableExtractionResult failed(String version, String warning) {
        return new TableExtractionResult(java.util.List.of(), Status.FAILED,
                java.util.List.of(warning), 0, 0, version);
    }
}