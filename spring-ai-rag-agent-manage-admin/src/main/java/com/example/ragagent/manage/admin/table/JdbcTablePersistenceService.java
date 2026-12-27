package com.example.ragagent.manage.admin.table;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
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
    private final ColumnAnalysisService columnAnalysis;

    public JdbcTablePersistenceService(JdbcTemplate jdbc, PlatformTransactionManager txManager,
                                       TableProperties props, ObjectMapper objectMapper,
                                       ColumnAnalysisService columnAnalysis) {
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(txManager);
        this.tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.props = props;
        this.objectMapper = objectMapper;
        this.columnAnalysis = columnAnalysis;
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
        int countedTables = 0;
        int reviewTables = 0;
        int rejectedTables = 0;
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
            if (outcome.counted()) {
                countedTables++;
            }
            if (outcome.review()) {
                reviewTables++;
            }
            if (outcome.rejected()) {
                rejectedTables++;
            }
            if (!outcome.complete()) {
                dropped = true;
            }
        }
        String status = tablesStatus(extraction, tableIds, countedTables, reviewTables,
                rejectedTables, dropped);
        if ("PARTIAL".equals(status) && countedTables > 0 && reviewTables > 0 && !dropped) {
            warnings.add("COLUMN_REVIEW");
        }
        String warn = TableExtractionService.summarizeWarnings(warnings, WARN_CHARS);
        jdbc.update("UPDATE document SET table_extract_status = ?, table_count = ?,"
                        + " table_extract_warn = ? WHERE id = ?",
                status, countedTables, warn, docId);
        return new Persisted(tableIds, countedTables, status, warn);
    }

    /** 表级持久化结果：counted=有可用列（计入 table_count）、review=0 可用列、rejected=空表。 */
    private record InsertOutcome(Long tableId, boolean counted, boolean complete,
                                 boolean review, boolean rejected) {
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
        ColumnAnalysisService.TableAnalysis tableAnalysis = status.equals("REJECTED")
                ? new ColumnAnalysisService.TableAnalysis(List.of(), 0.0, 0, 0)
                : columnAnalysis.analyze(kbId, block);
        double tableConfidence = tableAnalysis.columns().isEmpty() ? block.confidence()
                : tableAnalysis.tableConfidence();
        if (!status.equals("REJECTED")) {
            // P1-1：列级 usable 驱动——0 可用列才 NEEDS_REVIEW；有可用列但有 review 列 → PARTIAL
            if (tableAnalysis.usableCount() == 0) {
                status = "NEEDS_REVIEW";
            } else if (tableAnalysis.reviewCount() > 0) {
                status = "PARTIAL";
            } else {
                status = "EXTRACTED";
            }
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
                nonEmpty, countMerged(effectiveRows), status, tableConfidence,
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
            ColumnAnalysisService.ColumnAnalysis analysis = columnAnalysis.columnAt(tableAnalysis, col);
            columnArgs.add(new Object[]{IdWorker.getId(), tableId, col,
                    trim(column == null ? null : column.headerText(), 500),
                    trim(column == null ? null : column.headerPath(), 1000),
                    trim(analysis.normalizedName(), 128), trim(analysis.inferredType(), 16),
                    analysis.typeConfidence(), analysis.semanticGroup(),
                    analysis.groupConfidence(), analysis.dictionarySource(),
                    trim(analysis.dictionaryReason(), 255), analysis.needsReview() ? 1 : 0,
                    column == null ? null : column.align()});
        }
        if (!columnArgs.isEmpty()) {
            jdbc.batchUpdate("""
                    INSERT INTO document_table_column (id, table_id, col_index, header_text,
                      header_path, normalized_name, inferred_type, type_confidence,
                      semantic_group, group_confidence, dictionary_source, dictionary_reason,
                      needs_review, align)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""", columnArgs);
        }
        insertRowsAndCells(tableId, effectiveRows, inferredTypes(tableAnalysis));
        boolean counted = "EXTRACTED".equals(status) || "PARTIAL".equals(status);
        boolean hasReview = tableAnalysis.reviewCount() > 0;
        boolean rejected = "REJECTED".equals(status);
        return new InsertOutcome(tableId, counted, complete, hasReview, rejected);
    }

    private void insertRowsAndCells(long tableId, List<TableRow> rows,
                                    Map<Integer, String> inferredTypes) {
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
                cellArgs.add(cellArgs(rowId, tableId,
                        row.rowType() == TableRow.RowType.HEADER
                                ? cell : typeCell(cell, inferredTypes.get(cell.colIndex()))));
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
        Long epochMs = cell.valueEpochMs() == null
                ? epochMillis(cell.valueDate()) : cell.valueEpochMs();
        return new Object[]{IdWorker.getId(), tableId, rowId, cell.rowIndex(), cell.colIndex(),
                valueText, cell.valueNum(), timestamp(cell.valueDate()), epochMs,
                cell.valueType() == null ? "TEXT" : cell.valueType().name(),
                trim(cell.rawText(), 1000), cell.merged() ? 1 : 0,
                cell.merged() ? cell.mergeOriginRow() : null,
                cell.merged() ? cell.mergeOriginCol() : null,
                Math.max(1, cell.mergeRowSpan()), Math.max(1, cell.mergeColSpan()),
                cell.confidence() == 0.0 ? null : BigDecimal.valueOf(cell.confidence()),
                toJson(cell.warnings())};
    }

    // ===== P1：docx/md 文本单元格按列类型补 value_num/value_date =====

    private static final String TYPE_PARSE_FAILED = "TYPE_PARSE_FAILED";

    private static final List<DateTimeFormatter> DATE_TIME_FORMATS = List.of(
            DateTimeFormatter.ofPattern("yyyy-M-d H:m:s"),
            DateTimeFormatter.ofPattern("yyyy-M-d H:m"),
            DateTimeFormatter.ofPattern("yyyy/M/d H:m:s"),
            DateTimeFormatter.ofPattern("yyyy/M/d H:m"),
            DateTimeFormatter.ofPattern("yyyy年M月d日 H:m:s"),
            DateTimeFormatter.ofPattern("yyyy年M月d日 H:m"));

    private static final List<DateTimeFormatter> DATE_FORMATS = List.of(
            DateTimeFormatter.ISO_LOCAL_DATE,
            DateTimeFormatter.ofPattern("yyyy/M/d"),
            DateTimeFormatter.ofPattern("yyyy.M.d"),
            DateTimeFormatter.ofPattern("yyyy年M月d日"));

    private static Map<Integer, String> inferredTypes(
            ColumnAnalysisService.TableAnalysis analysis) {
        Map<Integer, String> types = new LinkedHashMap<>();
        for (ColumnAnalysisService.ColumnAnalysis column : analysis.columns()) {
            types.put(column.colIndex(), column.inferredType());
        }
        return types;
    }

    /**
     * 落库前类型化：docx/md 提取器只产 TEXT，列字典却把「金额/日期/学号」推断为 MONEY/NUMBER/DATE；
     * 这里按列类型补 {@code value_num/value_date}（显示值 value_text 不变），解析失败保留 TEXT 并加
     * 稳定 warning {@code TYPE_PARSE_FAILED}。已有的 NUMBER/MONEY/DATE 单元格原样保留。
     */
    static TableCell typeCell(TableCell cell, String inferredType) {
        if (cell.valueType() != TableCell.CellType.TEXT || cell.valueText() == null
                || inferredType == null || inferredType.isBlank()) {
            return cell;
        }
        String type = inferredType.strip().toUpperCase(Locale.ROOT);
        String text = cell.valueText().strip();
        if (text.isEmpty()) {
            return cell;
        }
        return switch (type) {
            case "NUMBER", "MONEY" -> {
                BigDecimal number = parseDecimal(text);
                yield number == null ? parseFailed(cell)
                        : typed(cell, "MONEY".equals(type)
                                ? TableCell.CellType.MONEY : TableCell.CellType.NUMBER, number,
                                null);
            }
            case "DATE" -> {
                LocalDateTime dateTime = parseDateTimeText(text);
                yield dateTime == null ? parseFailed(cell)
                        : typed(cell, TableCell.CellType.DATE, null,
                                dateTime.toLocalDate().atStartOfDay());
            }
            case "DATETIME" -> {
                LocalDateTime dateTime = parseDateTimeText(text);
                yield dateTime == null ? parseFailed(cell)
                        : typed(cell, TableCell.CellType.DATETIME, null, dateTime);
            }
            case "BOOL" -> isBoolText(text)
                    ? typed(cell, TableCell.CellType.BOOL, null, null) : parseFailed(cell);
            default -> cell;
        };
    }

    private static TableCell typed(TableCell cell, TableCell.CellType type, BigDecimal number,
                                   LocalDateTime date) {
        List<String> warnings = cell.warnings() == null
                ? List.of() : List.copyOf(cell.warnings());
        return new TableCell(cell.rowIndex(), cell.colIndex(), cell.sourceRowNo(),
                cell.sourceColNo(), cell.valueText(), cell.rawText(), type, number, date, null,
                cell.merged(), cell.mergeOriginRow(), cell.mergeOriginCol(),
                cell.mergeRowSpan(), cell.mergeColSpan(), cell.confidence(), warnings);
    }

    private static TableCell parseFailed(TableCell cell) {
        List<String> warnings = cell.warnings() == null
                ? new ArrayList<>() : new ArrayList<>(cell.warnings());
        warnings.add(TYPE_PARSE_FAILED);
        return new TableCell(cell.rowIndex(), cell.colIndex(), cell.sourceRowNo(),
                cell.sourceColNo(), cell.valueText(), cell.rawText(),
                TableCell.CellType.TEXT, null, null, null, cell.merged(),
                cell.mergeOriginRow(), cell.mergeOriginCol(), cell.mergeRowSpan(),
                cell.mergeColSpan(), cell.confidence(), warnings);
    }

    static BigDecimal parseDecimal(String text) {
        String normalized = text.replace(",", "").replace("，", "")
                .replace("￥", "").replace("¥", "").replace("$", "")
                .replace("€", "").replace("£", "").replace(" ", "")
                .replace("\u00A0", "");
        if (normalized.endsWith("元")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        if (!normalized.matches("[+-]?\\d+(\\.\\d+)?")) {
            return null;
        }
        try {
            BigDecimal decimal = new BigDecimal(normalized);
            if (decimal.scale() > 10 || decimal.precision() - decimal.scale() > 28) {
                return null;
            }
            return decimal;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    static LocalDateTime parseDateTimeText(String text) {
        String value = text.strip();
        try {
            return LocalDateTime.parse(value);
        } catch (RuntimeException ignored) {
            // 继续尝试常见格式
        }
        for (DateTimeFormatter format : DATE_TIME_FORMATS) {
            try {
                return LocalDateTime.parse(value, format);
            } catch (RuntimeException ignored) {
                // 下一格式
            }
        }
        LocalDate date = parseDateText(value);
        return date == null ? null : date.atStartOfDay();
    }

    private static LocalDate parseDateText(String value) {
        try {
            return LocalDate.parse(value);
        } catch (RuntimeException ignored) {
            // 继续尝试常见格式
        }
        for (DateTimeFormatter format : DATE_FORMATS) {
            try {
                return LocalDate.parse(value, format);
            } catch (RuntimeException ignored) {
                // 下一格式
            }
        }
        return null;
    }

    private static boolean isBoolText(String text) {
        String value = text.strip().toLowerCase(Locale.ROOT);
        return "true".equals(value) || "false".equals(value) || "是".equals(value)
                || "否".equals(value) || "1".equals(value) || "0".equals(value);
    }

    private Long epochMillis(LocalDateTime value) {
        return value == null ? null
                : value.atZone(ZoneId.of(props.getTimezone())).toInstant().toEpochMilli();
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
     * 文档级表格状态（P1-1 列级语义）：usable 表驱动——有可用列的表才算「有可用数据」。
     *
     * <ul>
     *   <li>有 usable 表 + review 列 → {@code PARTIAL}（调用方补 {@code COLUMN_REVIEW}）；</li>
     *   <li>有 usable 表、无 review → {@code EXTRACTED}；截断/部分表 → {@code PARTIAL}；</li>
     *   <li>表行存在但 0 usable → {@code REVIEW}；全 REJECTED → {@code PARTIAL}；无表 → {@code NONE}。</li>
     * </ul>
     */
    private static String tablesStatus(TableExtractionResult extraction, List<Long> tableIds,
                                       int countedTables, int reviewTables, int rejectedTables,
                                       boolean dropped) {
        if (extraction.status() == TableExtractionResult.Status.FAILED) {
            return "FAILED";
        }
        if (countedTables > 0) {
            if (dropped || extraction.status() == TableExtractionResult.Status.PARTIAL
                    || reviewTables > 0) {
                return "PARTIAL";
            }
            return "EXTRACTED";
        }
        if (!tableIds.isEmpty() && rejectedTables < tableIds.size()) {
            return "REVIEW";    // 表行都在，但没有任何可用列
        }
        if (!tableIds.isEmpty()) {
            return "PARTIAL";   // 全部 REJECTED（空表/超限）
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