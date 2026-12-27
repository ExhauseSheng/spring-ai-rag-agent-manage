package com.example.ragagent.manage.admin.table;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.example.ragagent.manage.admin.common.LogSafe;

import tools.jackson.databind.ObjectMapper;

/**
 * V17 表格落库（JdbcTemplate + 独立事务）。
 *
 * <p><b>事务边界</b>：{@code replace} 用 REQUIRES_NEW——「删旧表 + 批量插新表 + 更新 document.table_*」
 * 同一事务，失败整体回滚（旧表保留，§8.2）。失败后**另起短事务**写
 * {@code table_extract_status=PARTIAL} + {@code REPARSE_FAILED_KEPT_PREVIOUS}，
 * 让 A6/A7 知道「表是旧的但可用」而不是把它们屏蔽掉。</p>
 *
 * <p><b>上限</b>在落库前强制（§1.2）：超限只影响表/文档级 status 与 warning，
 * 文档本身仍 SUCCESS（由接入层保证）。警告只记稳定 code，不含单元格内容。</p>
 */
@Service
public class JdbcTablePersistenceService implements TablePersistenceService {

    private static final Logger log = LoggerFactory.getLogger(JdbcTablePersistenceService.class);

    /** 每批写入的单元格数。 */
    private static final int CELL_BATCH = 500;
    /** table_extract_warn 列宽。 */
    private static final int WARN_CHARS = 500;

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final TableProperties props;
    private final ObjectMapper objectMapper;

    public JdbcTablePersistenceService(JdbcTemplate jdbc, PlatformTransactionManager txManager,
                                       TableProperties props, ObjectMapper objectMapper) {
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(txManager);
        this.tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.props = props;
        this.objectMapper = objectMapper;
    }

    @Override
    public TablePersistResult replace(Long docId, TableExtractionResult extraction) {
        if (extraction == null || extraction.status() == TableExtractionResult.Status.UNSUPPORTED) {
            return new TablePersistResult(List.of(), 0, "UNSUPPORTED", "UNSUPPORTED_FORMAT");
        }
        Long kbId;
        boolean hasPrevious;
        try {
            kbId = jdbc.queryForObject("SELECT kb_id FROM document WHERE id = ?", Long.class, docId);
            Integer count = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM document_table WHERE doc_id = ?", Integer.class, docId);
            hasPrevious = count != null && count > 0;
        } catch (Exception e) {
            log.warn("event=table_persist docId={} phase=probe reason={}", docId,
                    LogSafe.reason(LogSafe.TABLE_PERSIST_FAILED, e));
            return new TablePersistResult(List.of(), 0, "FAILED", "DOC_NOT_FOUND");
        }
        try {
            Persisted persisted = tx.execute(status -> writeAll(docId, kbId, extraction));
            return new TablePersistResult(persisted.tableIds(), persisted.validTableCount(),
                    persisted.status(), persisted.warn());
        } catch (Exception e) {
            log.warn("event=table_persist docId={} phase=write reason={}", docId,
                    LogSafe.reason(LogSafe.TABLE_PERSIST_FAILED, e));
            markFailedKeepingPrevious(docId, hasPrevious);
            return new TablePersistResult(List.of(), 0, "FAILED",
                    hasPrevious ? "REPARSE_FAILED_KEPT_PREVIOUS" : "PERSIST_FAILED");
        }
    }

    private record Persisted(List<Long> tableIds, int validTableCount, String status, String warn) {
    }

    private Persisted writeAll(Long docId, Long kbId, TableExtractionResult extraction) {
        jdbc.update("DELETE FROM document_table WHERE doc_id = ?", docId);

        List<TableBlock> blocks = extraction.tables() == null ? List.of() : extraction.tables();
        int maxTables = Math.max(0, props.getMaxTablesPerDoc());
        boolean dropped = extraction.status() == TableExtractionResult.Status.PARTIAL;
        List<String> warnings = new ArrayList<>(extraction.warnings() == null
                ? List.of() : extraction.warnings());
        List<Long> tableIds = new ArrayList<>();
        int validTables = 0;
        int usedDocCells = 0;
        for (int i = 0; i < blocks.size(); i++) {
            if (i >= maxTables) {
                warnings.add("TABLE_LIMIT");
                dropped = true;
                break;
            }
            TableBlock block = blocks.get(i);
            int nonEmpty = block.nonEmptyCellCount();
            if (nonEmpty > Math.max(1, props.getMaxCellsPerTable())) {
                warnings.add("TABLE_CELL_LIMIT");
                dropped = true;
                continue;
            }
            if (usedDocCells + nonEmpty > Math.max(1, props.getMaxCellsPerDoc())) {
                warnings.add("DOC_CELL_LIMIT");
                dropped = true;
                continue;
            }
            usedDocCells += nonEmpty;
            InsertOutcome outcome = insertTable(docId, kbId, block, warnings);
            tableIds.add(outcome.tableId());
            if (outcome.valid()) {
                validTables++;
            }
            if (!outcome.complete()) {
                dropped = true;
            }
        }
        String status = tablesStatus(extraction, tableIds, validTables, dropped);
        String warn = TableExtractionService.summarizeWarnings(warnings, WARN_CHARS);
        jdbc.update("UPDATE document SET table_extract_status = ?, table_count = ?,"
                        + " table_extract_warn = ? WHERE id = ?",
                status, validTables, warn, docId);
        return new Persisted(tableIds, validTables, status, warn);
    }

    /** 表级持久化结果：status 是否有效（计入 table_count）、是否完整插完（未被截断）。 */
    private record InsertOutcome(Long tableId, boolean valid, boolean complete) {
    }

    private InsertOutcome insertTable(Long docId, Long kbId, TableBlock block,
                                      List<String> warnings) {
        long tableId = IdWorker.getId();
        List<String> tableWarnings = new ArrayList<>(block.warnings() == null
                ? List.of() : block.warnings());
        int maxRows = Math.max(1, props.getMaxRowsPerTable());
        int maxCols = Math.max(1, props.getMaxColsPerTable());
        List<TableRow> rows = block.rows() == null ? List.of() : block.rows();
        boolean complete = true;
        if (rows.size() > maxRows) {
            rows = rows.subList(0, maxRows);
            tableWarnings.add("ROW_LIMIT");
            complete = false;
        }
        int logicalCols = Math.max(0, Math.min(block.columnCount(), maxCols));
        if (block.columnCount() > maxCols) {
            tableWarnings.add("COL_LIMIT");
            complete = false;
        }
        // 合并展开上限：超出部分退化为普通单元格（不丢数据，只丢 merge 元信息）
        int mergedBudget = Math.max(0, props.getMaxMergedRegions());
        boolean mergedOverflow = false;
        List<TableRow> effectiveRows = new ArrayList<>(rows.size());
        int keptMerged = 0;
        int nonEmpty = 0;
        for (TableRow row : rows) {
            List<TableCell> cells = new ArrayList<>();
            for (TableCell cell : row.cells()) {
                if (cell.colIndex() >= logicalCols) {
                    continue;
                }
                TableCell effective = cell;
                if (cell.merged()) {
                    if (keptMerged >= mergedBudget) {
                        mergedOverflow = true;
                        effective = new TableCell(cell.rowIndex(), cell.colIndex(),
                                cell.sourceRowNo(), cell.sourceColNo(), cell.valueText(),
                                cell.rawText(), cell.valueType(), cell.valueNum(),
                                cell.valueDate(), cell.valueEpochMs(), false, -1, -1, 1, 1,
                                cell.confidence(), cell.warnings());
                    } else {
                        keptMerged++;
                    }
                }
                cells.add(effective);
                if (effective.valueType() != TableCell.CellType.EMPTY) {
                    nonEmpty++;
                }
            }
            effectiveRows.add(new TableRow(row.rowIndex(), row.sourceRowNo(), row.rowType(),
                    cells, row.cellCount(), row.confidence(), row.warnings()));
        }
        if (mergedOverflow) {
            tableWarnings.add("MERGED_LIMIT");
        }
        String status = block.rows().stream().anyMatch(r -> !r.cells().isEmpty()) ? "EXTRACTED"
                : "REJECTED";
        if (nonEmpty == 0) {
            status = "REJECTED";
        }
        jdbc.update("""
                INSERT INTO document_table (id, kb_id, doc_id, table_index, caption, source_type,
                  source_ref, sheet_name, page_no, header_row_count, column_count, data_row_count,
                  cell_count, merged_cell_count, status, confidence, extractor_version,
                  schema_version, warnings_json)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1, ?)""",
                tableId, kbId, docId, block.tableIndex(), trim(block.caption(), 500),
                block.sourceType() == null ? "DOCX" : block.sourceType().name(),
                trim(block.sourceRef(), 255), block.sheetName(), block.pageNo(),
                block.headerRowCount(), logicalCols, Math.max(0, effectiveRows.size()
                        - Math.min(block.headerRowCount(), effectiveRows.size())),
                nonEmpty, countMerged(effectiveRows), status, block.confidence(),
                trim(block.extractorVersion(), 32),
                toJson(tableWarnings));

        Map<Integer, TableColumn> columnByIndex = new LinkedHashMap<>();
        if (block.columns() != null) {
            for (TableColumn column : block.columns()) {
                columnByIndex.putIfAbsent(column.colIndex(), column);
            }
        }
        List<Object[]> columnArgs = new ArrayList<>();
        for (int col = 0; col < logicalCols; col++) {
            TableColumn column = columnByIndex.get(col);
            columnArgs.add(new Object[]{IdWorker.getId(), tableId, col,
                    trim(column == null ? null : column.headerText(), 500),
                    trim(column == null ? null : column.headerPath(), 1000),
                    column == null ? null : column.align()});
        }
        if (!columnArgs.isEmpty()) {
            jdbc.batchUpdate("""
                    INSERT INTO document_table_column (id, table_id, col_index, header_text,
                      header_path, align, dictionary_source, needs_review)
                    VALUES (?, ?, ?, ?, ?, ?, 'NONE', 0)""", columnArgs);
        }
        insertRowsAndCells(tableId, effectiveRows);
        return new InsertOutcome(tableId, "EXTRACTED".equals(status), complete);
    }

    private void insertRowsAndCells(long tableId, List<TableRow> rows) {
        List<Object[]> rowArgs = new ArrayList<>(rows.size());
        List<Long> rowIds = new ArrayList<>(rows.size());
        for (TableRow row : rows) {
            long rowId = IdWorker.getId();
            rowIds.add(rowId);
            int nonEmpty = 0;
            for (TableCell cell : row.cells()) {
                if (cell.valueType() != TableCell.CellType.EMPTY) {
                    nonEmpty++;
                }
            }
            rowArgs.add(new Object[]{rowId, tableId, row.rowIndex(), row.sourceRowNo(),
                    row.rowType() == null ? "DATA" : row.rowType().name(), nonEmpty,
                    row.confidence(), toJson(row.warnings())});
        }
        if (!rowArgs.isEmpty()) {
            jdbc.batchUpdate("""
                    INSERT INTO document_table_row (id, table_id, row_index, source_row_no,
                      row_type, cell_count, confidence, warnings_json)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?)""", rowArgs);
        }
        List<Object[]> cellArgs = new ArrayList<>(Math.min(CELL_BATCH * 4, 512));
        int total = 0;
        for (int r = 0; r < rows.size(); r++) {
            TableRow row = rows.get(r);
            long rowId = rowIds.get(r);
            for (TableCell cell : row.cells()) {
                if (cell.valueType() == TableCell.CellType.EMPTY) {
                    continue;   // 空占位不落库（§2.2），逻辑列号仍由行/列保留
                }
                cellArgs.add(cellArgs(rowId, tableId, cell));
                total++;
                if (cellArgs.size() >= CELL_BATCH) {
                    jdbc.batchUpdate(CELL_SQL, cellArgs);
                    cellArgs.clear();
                }
            }
        }
        if (!cellArgs.isEmpty()) {
            jdbc.batchUpdate(CELL_SQL, cellArgs);
        }
        if (total > 0) {
            log.debug("表格单元格落库 tableId={} cells={}", tableId, total);
        }
    }

    private static final String CELL_SQL = """
            INSERT INTO document_table_cell (id, table_id, row_id, row_index, col_index,
              value_text, value_num, value_date, value_epoch_ms, value_type, raw_text,
              is_merged, merge_origin_row, merge_origin_col, merge_row_span, merge_col_span,
              confidence, warnings_json)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""";

    private Object[] cellArgs(long rowId, long tableId, TableCell cell) {
        int maxChars = Math.max(1, props.getMaxCellChars());
        String valueText = trim(cell.valueText(), maxChars);
        return new Object[]{IdWorker.getId(), tableId, rowId, cell.rowIndex(), cell.colIndex(),
                valueText, cell.valueNum(), timestamp(cell.valueDate()), cell.valueEpochMs(),
                cell.valueType() == null ? "TEXT" : cell.valueType().name(),
                trim(cell.rawText(), 1000), cell.merged() ? 1 : 0,
                cell.merged() ? cell.mergeOriginRow() : null,
                cell.merged() ? cell.mergeOriginCol() : null,
                Math.max(1, cell.mergeRowSpan()), Math.max(1, cell.mergeColSpan()),
                cell.confidence() == 0.0 ? null : BigDecimal.valueOf(cell.confidence()),
                toJson(cell.warnings())};
    }

    /** 失败（回滚后）：旧表保留可用，只把文档级状态改成 PARTIAL + 稳定原因。 */
    private void markFailedKeepingPrevious(Long docId, boolean hasPrevious) {
        String warn = hasPrevious ? "REPARSE_FAILED_KEPT_PREVIOUS" : "PERSIST_FAILED";
        try {
            tx.executeWithoutResult(status -> jdbc.update(
                    "UPDATE document SET table_extract_status = 'PARTIAL',"
                            + " table_extract_warn = ? WHERE id = ?", warn, docId));
        } catch (Exception e) {
            log.warn("event=table_persist docId={} phase=mark reason={}", docId,
                    LogSafe.reason(LogSafe.TABLE_PERSIST_FAILED, e));
        }
    }

    /**
     * 文档级表格状态（深审 P2-2）：**只用「有效表数」判断**——全表 REJECTED 时不能报 EXTRACTED，
     * 否则 doc 状态与数据（table_count=0）自相矛盾。全 REJECTED → PARTIAL。
     */
    private static String tablesStatus(TableExtractionResult extraction, List<Long> tableIds,
                                       int validTables, boolean dropped) {
        if (extraction.status() == TableExtractionResult.Status.FAILED) {
            return "FAILED";
        }
        if (validTables > 0) {
            return dropped || extraction.status() == TableExtractionResult.Status.PARTIAL
                    ? "PARTIAL" : "EXTRACTED";
        }
        if (!tableIds.isEmpty()) {
            return "PARTIAL";   // 有表行但全部 REJECTED（空表/超限）
        }
        if (dropped) {
            return "PARTIAL";
        }
        return "NONE";
    }

    private static int countMerged(List<TableRow> rows) {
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

    private String toJson(List<String> warnings) {
        if (warnings == null || warnings.isEmpty()) {
            return null;
        }
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (String warning : warnings) {
            if (warning != null && !warning.isBlank()) {
                counts.merge(warning, 1, Integer::sum);
            }
        }
        if (counts.isEmpty()) {
            return null;
        }
        return objectMapper.writeValueAsString(counts);
    }

    private static Timestamp timestamp(LocalDateTime value) {
        return value == null ? null : Timestamp.valueOf(value);
    }

    private static String trim(String value, int max) {
        if (value == null) {
            return null;
        }
        String text = value.strip();
        if (text.isEmpty()) {
            return null;
        }
        return text.length() <= max ? text : text.substring(0, max);
    }

    /** 供测试/排查：稳定 code 去重（保留首次出现顺序）。 */
    static List<String> distinct(List<String> warnings) {
        return new ArrayList<>(new LinkedHashSet<>(warnings));
    }
}