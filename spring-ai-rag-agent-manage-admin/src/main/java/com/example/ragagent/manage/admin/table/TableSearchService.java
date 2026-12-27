package com.example.ragagent.manage.admin.table;

import java.util.List;

/**
 * A6 表检索（B 批工具直接用；本卡只实现，不做工具执行）。
 *
 * <p>返回**元数据**（表 id/标题/评分/列摘要/行数），不含样例值与行数据；只返回当前 kb、
 * 可用状态（EXTRACTED/PARTIAL）且至少 1 个 usable 列的表。</p>
 */
public interface TableSearchService {

    /** 列摘要（needsReview 标记到列，供工具过滤）。 */
    record ColumnSummary(int colIndex, String headerText, String normalizedName,
                         String inferredType, String semanticGroup, boolean needsReview) {
    }

    /**
     * @param sourceRef 表来源展示值（标题链/sheet）；可为 null
     * @param sheetName xlsx sheet 名；非 xlsx 为 null
     */
    record TableHit(long tableId, String caption, double score, int schemaVersion,
                    List<ColumnSummary> columns, int rowCount, String sourceRef,
                    String sheetName) {
    }

    List<TableHit> searchTables(long kbId, String query, int topK);

    boolean isEnabled();
}