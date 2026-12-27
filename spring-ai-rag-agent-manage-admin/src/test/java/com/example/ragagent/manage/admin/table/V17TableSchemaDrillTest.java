package com.example.ragagent.manage.admin.table;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.List;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import tools.jackson.databind.ObjectMapper;

/**
 * V17 隔离库真钻（**不启动 Spring 上下文**）：在临时 schema {@value #DB} 上按仓库迁移脚本
 * V1–V17 全量 migrate，验证「建表/索引/外键级联/替换事务/失败保留旧表」。
 *
 * <p>不写 b1a_1226 的任何业务行：真库上只做 Flyway 应用（应用启动时自动完成），
 * 数据面验证放在本临时 schema，避免误删评测库里的 document/table。</p>
 */
class V17TableSchemaDrillTest {

    /** 每次运行独立 schema（与 TableToolQueryServiceDbTest 同口径），跑完 DROP，避免残留。 */
    private static final String DB = "table_b1_1226_" + ProcessHandle.current().pid() + "_"
            + Integer.toHexString((int) (System.nanoTime() & 0xFFFFFF));
    private static final String SERVER_URL = "jdbc:mysql://127.0.0.1:3306/"
            + "?useUnicode=true&characterEncoding=utf8&serverTimezone=Asia/Shanghai"
            + "&allowPublicKeyRetrieval=true&useSSL=false";
    private static final String URL = "jdbc:mysql://127.0.0.1:3306/" + DB
            + "?useUnicode=true&characterEncoding=utf8&serverTimezone=Asia/Shanghai"
            + "&allowPublicKeyRetrieval=true&useSSL=false";

    private static DriverManagerDataSource dataSource;
    private static JdbcTemplate jdbc;
    private static JdbcTablePersistenceService persistence;

    @BeforeAll
    static void migrateFreshSchema() throws Exception {
        try (Connection conn = DriverManager.getConnection(SERVER_URL, "root", "root");
             Statement st = conn.createStatement()) {
            st.execute("DROP DATABASE IF EXISTS `" + DB + "`");
            st.execute("CREATE DATABASE `" + DB + "` DEFAULT CHARACTER SET utf8mb4 "
                    + "COLLATE utf8mb4_general_ci");
        }
        dataSource = new DriverManagerDataSource(URL, "root", "root");
        Flyway flyway = Flyway.configure()
                .dataSource(dataSource)
                .locations("classpath:db/migration")
                .cleanDisabled(true)
                .load();
        flyway.migrate();
        jdbc = new JdbcTemplate(dataSource);
        TableProperties props = new TableProperties();
        props.setEnabled(true);
        persistence = new JdbcTablePersistenceService(jdbc,
                new DataSourceTransactionManager(dataSource), props, new ObjectMapper(),
                analyzer(jdbc));
        seedKbAndDocument(1L, 100L);
        seedKbAndDocument(2L, 200L);
    }

    @AfterAll
    static void dropSchema() {
        try (Connection conn = DriverManager.getConnection(SERVER_URL, "root", "root");
             Statement st = conn.createStatement()) {
            st.execute("DROP DATABASE IF EXISTS `" + DB + "`");
        } catch (SQLException ignored) {
            // 清理失败不影响结论（唯一库名保证下次运行不受影响）
        }
    }

    private static ColumnAnalysisService analyzer(JdbcTemplate jdbc) {
        TableDictionaryProperties dictProps = new TableDictionaryProperties();
        return new ColumnAnalysisService(jdbc, new ColumnDictionary(dictProps), dictProps,
                List.of());
    }

    private static void seedKbAndDocument(long kbId, long docId) {
        jdbc.update("INSERT INTO knowledge_base (id, name, created_by) VALUES (?, ?, ?)",
                kbId, "kb-" + kbId, 7L);
        jdbc.update("""
                INSERT INTO document (id, kb_id, filename, ext, size_bytes, stored_path, status,
                  split_strategy, split_target_length, split_overlap, split_heading_level,
                  uploaded_by)
                VALUES (?, ?, 'a.docx', 'docx', 10, 'p', 'SUCCESS', 'RECURSIVE_SEPARATOR',
                  500, 50, 2, 7)""", docId, kbId);
    }

    private static final String[] DRILL_HEADERS = {"客户", "金额", "数量", "日期", "备注"};

    private static TableBlock block(int index, String caption, int headerRows, int dataRows,
                                    int cols) {
        List<TableColumn> columns = new java.util.ArrayList<>();
        for (int c = 0; c < cols; c++) {
            String header = c < DRILL_HEADERS.length ? DRILL_HEADERS[c] : "列" + c;
            columns.add(new TableColumn(c, header, header, null));
        }
        List<TableRow> rows = new java.util.ArrayList<>();
        for (int r = 0; r < headerRows + dataRows; r++) {
            List<TableCell> cells = new java.util.ArrayList<>();
            for (int c = 0; c < cols; c++) {
                String header = c < DRILL_HEADERS.length ? DRILL_HEADERS[c] : "列" + c;
                if (r < headerRows) {
                    cells.add(TableCell.text(r, c, header, r + 1, null));
                } else if (c == 0) {
                    cells.add(TableCell.text(r, c, "客户" + r, r + 1, null));
                } else if (c == 3) {
                    cells.add(TableCell.text(r, c, "2026-01-0" + ((r % 9) + 1), r + 1, null));
                } else {
                    cells.add(new TableCell(r, c, r + 1, null, String.valueOf(r * 10 + c), null,
                            TableCell.CellType.NUMBER,
                            java.math.BigDecimal.valueOf(r * 10L + c), null, null, false, -1, -1,
                            1, 1, 0.5, List.of()));
                }
            }
            rows.add(new TableRow(r, r + 1,
                    r < headerRows ? TableRow.RowType.HEADER : TableRow.RowType.DATA,
                    cells, cols, 0.5, List.of()));
        }
        return new TableBlock(index, caption, TableBlock.SourceType.DOCX, "ref", null, null,
                headerRows, columns, rows, 0.5, List.of(), "poi-docx-1");
    }

    private static TableExtractionResult extraction(TableBlock... blocks) {
        int cells = 0;
        for (TableBlock block : blocks) {
            cells += block.nonEmptyCellCount();
        }
        return new TableExtractionResult(List.of(blocks),
                blocks.length == 0 ? TableExtractionResult.Status.NONE
                        : TableExtractionResult.Status.EXTRACTED,
                List.of(), cells, 0, "poi-docx-1");
    }

    @Test
    void schemaHasSixTablesAndThreeDocumentColumns() {
        List<String> tables = jdbc.queryForList(
                "SELECT table_name FROM information_schema.tables WHERE table_schema = ?",
                String.class, DB);
        assertThat(tables).contains("document_table", "document_table_row",
                "document_table_column", "document_table_cell", "column_synonym",
                "qa_tool_state");
        List<String> docColumns = jdbc.queryForList(
                "SELECT column_name FROM information_schema.columns WHERE table_schema = ?"
                        + " AND table_name = 'document'", String.class, DB);
        assertThat(docColumns).contains("table_extract_status", "table_count",
                "table_extract_warn");
        List<String> indexes = jdbc.queryForList(
                "SELECT DISTINCT index_name FROM information_schema.statistics"
                        + " WHERE table_schema = ? AND table_name IN"
                        + " ('document_table_cell','document_table')", String.class, DB);
        assertThat(indexes).contains("idx_cell_pos", "idx_cell_col_text", "idx_cell_col_num",
                "uk_doc_table", "idx_table_status");
    }

    @Test
    void replaceInsertsFullGridAndUpdatesDocumentCounters() {
        TableExtractionResult extraction = extraction(block(0, "表A", 1, 2, 2));

        TablePersistenceService.TablePersistResult result = persistence.replace(100L, extraction);

        assertThat(result.tableIds()).hasSize(1);
        assertThat(result.status()).isEqualTo("EXTRACTED");
        assertThat(jdbc.queryForObject(
                "SELECT table_extract_status FROM document WHERE id = 100", String.class))
                .isEqualTo("EXTRACTED");
        assertThat(jdbc.queryForObject("SELECT table_count FROM document WHERE id = 100",
                Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT column_count FROM document_table WHERE doc_id = 100",
                Integer.class)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT header_row_count FROM document_table"
                + " WHERE doc_id = 100", Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT data_row_count FROM document_table"
                + " WHERE doc_id = 100", Integer.class)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM document_table_row"
                + " WHERE table_id = ?", Integer.class, result.tableIds().get(0))).isEqualTo(3);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM document_table_column"
                + " WHERE table_id = ?", Integer.class, result.tableIds().get(0))).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM document_table_cell"
                + " WHERE table_id = ?", Integer.class, result.tableIds().get(0))).isEqualTo(6);
    }

    @Test
    void replaceDeletesPreviousTablesInSameTransaction() {
        persistence.replace(100L, extraction(block(0, "旧表", 1, 1, 2),
                block(1, "旧表2", 1, 1, 2)));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM document_table WHERE doc_id = 100",
                Integer.class)).isEqualTo(2);

        TablePersistenceService.TablePersistResult result =
                persistence.replace(100L, extraction(block(0, "新表", 1, 1, 2)));

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM document_table WHERE doc_id = 100",
                Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT table_index FROM document_table WHERE doc_id = 100",
                Integer.class)).isZero();
        assertThat(result.tableCount()).isEqualTo(1);
    }

    @Test
    void tableCountOnlyCountsExtractedTables() {
        // 0 非空单元格 → REJECTED，不计入 table_count；doc 状态不能报 EXTRACTED（深审 P2-2）
        TableBlock emptyBlock = new TableBlock(0, "空表", TableBlock.SourceType.DOCX, null, null,
                null, 0, List.of(), List.of(), 0.5, List.of(), "poi-docx-1");
        TableExtractionResult extraction = new TableExtractionResult(List.of(emptyBlock),
                TableExtractionResult.Status.EXTRACTED, List.of(), 0, 0, "poi-docx-1");

        persistence.replace(100L, extraction);

        assertThat(jdbc.queryForObject("SELECT table_count FROM document WHERE id = 100",
                Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT status FROM document_table WHERE doc_id = 100",
                String.class)).isEqualTo("REJECTED");
        assertThat(jdbc.queryForObject("SELECT table_extract_status FROM document WHERE id = 100",
                String.class)).as("全 REJECTED 只能是 PARTIAL/REVIEW，不能 EXTRACTED")
                .isEqualTo("PARTIAL");
    }

    /** 深审 P2-1：先成功一次（旧表可用）→ 提取失败 → 旧表原 status 保留、doc=PARTIAL。 */
    @Test
    void extractionFailureAfterSuccessKeepsPreviousTablesUsable() {
        TablePersistenceService.TablePersistResult first =
                persistence.replace(100L, extraction(block(0, "旧A", 1, 1, 1),
                        block(1, "旧B", 1, 1, 1)));
        assertThat(first.status()).isEqualTo("EXTRACTED");

        TableExtractionService failing = org.mockito.Mockito.mock(TableExtractionService.class);
        org.mockito.Mockito.when(failing.extract(org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.anyString(),
                        org.mockito.ArgumentMatchers.anyString(),
                        org.mockito.ArgumentMatchers.anyString()))
                .thenReturn(TableExtractionResult.failed("poi-docx-1", "EXTRACT_FAILED"));
        com.example.ragagent.manage.admin.document.entity.KbDocument doc =
                new com.example.ragagent.manage.admin.document.entity.KbDocument();
        doc.setId(100L);
        doc.setKbId(1L);
        doc.setExt("docx");
        doc.setFilename("a.docx");
        doc.setStoredPath("p");
        TableProperties ingestProps = new TableProperties();
        ingestProps.setEnabled(true);
        TableIngestService ingest = new TableIngestService(ingestProps, failing,
                persistence, (docId, ids) -> {
                }, jdbc, Runnable::run);

        ingest.afterParseSuccess(doc);

        assertThat(jdbc.queryForObject("SELECT table_extract_status FROM document WHERE id = 100",
                String.class)).isEqualTo("PARTIAL");
        assertThat(jdbc.queryForObject("SELECT table_extract_warn FROM document WHERE id = 100",
                String.class)).contains("REPARSE_FAILED_KEPT_PREVIOUS");
        assertThat(jdbc.queryForList("SELECT status FROM document_table WHERE doc_id = 100",
                String.class)).as("旧表仍是 EXTRACTED（A6 可读）").containsOnly("EXTRACTED");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM document_table WHERE doc_id = 100",
                Integer.class)).isEqualTo(2);
    }

    @Test
    void documentDeleteCascadesTablesRowsColumnsAndCells() {
        TablePersistenceService.TablePersistResult result =
                persistence.replace(200L, extraction(block(0, "级联", 1, 1, 2)));
        long tableId = result.tableIds().get(0);
        jdbc.update("INSERT INTO column_synonym (id, kb_id, canonical_name, synonym,"
                + " synonym_norm) VALUES (9001, 2, '日期', '发生日期', '发生日期')");

        jdbc.update("DELETE FROM document WHERE id = 200");

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM document_table WHERE id = ?",
                Integer.class, tableId)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM document_table_row WHERE table_id = ?",
                Integer.class, tableId)).isZero();
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM document_table_column WHERE table_id = ?",
                Integer.class, tableId)).isZero();
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM document_table_cell WHERE table_id = ?",
                Integer.class, tableId)).isZero();

        jdbc.update("INSERT INTO qa_tool_state (id, kb_id, tool_name, state_key, state_json,"
                + " expires_at) VALUES (9002, 2, 't', 'k', '{}', NOW())");
        jdbc.update("DELETE FROM knowledge_base WHERE id = 2");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM column_synonym WHERE kb_id = 2",
                Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM qa_tool_state WHERE kb_id = 2",
                Integer.class)).isZero();
    }

    @Test
    void reparseFailureKeepsPreviousTablesAndMarksPartial() {
        TablePersistenceService.TablePersistResult first =
                persistence.replace(100L, extraction(block(0, "保留我", 1, 1, 1)));
        long keptTableId = first.tableIds().get(0);

        // 制造写入期失败：把「行」表改名（探测通过、父表插入也会通过，行插入必失败），事后改回
        jdbc.execute("RENAME TABLE document_table_row TO document_table_row_hold");
        TablePersistenceService.TablePersistResult failed;
        try {
            failed = persistence.replace(100L, extraction(block(0, "新表", 1, 1, 1)));
        } finally {
            jdbc.execute("RENAME TABLE document_table_row_hold TO document_table_row");
        }

        assertThat(failed.status()).isEqualTo("FAILED");
        assertThat(failed.warn()).isEqualTo("REPARSE_FAILED_KEPT_PREVIOUS");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM document_table WHERE id = ?",
                Integer.class, keptTableId)).as("旧表必须保留").isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT status FROM document_table WHERE id = ?",
                String.class, keptTableId)).as("旧表 status 不得被改成 FAILED").isEqualTo("EXTRACTED");
        assertThat(jdbc.queryForObject("SELECT table_extract_status FROM document WHERE id = 100",
                String.class)).isEqualTo("PARTIAL");
        assertThat(jdbc.queryForObject("SELECT table_extract_warn FROM document WHERE id = 100",
                String.class)).contains("REPARSE_FAILED_KEPT_PREVIOUS");
    }

    @Test
    void cellTextIsTruncatedAtConfiguredLimit() {
        TableCell longCell = new TableCell(1, 0, 2, null, "x".repeat(30), null,
                TableCell.CellType.TEXT, BigDecimal.ONE, LocalDateTime.now(), 1L,
                false, -1, -1, 1, 1, 0.5, List.of());
        TableBlock block = new TableBlock(0, "截断", TableBlock.SourceType.DOCX, null, null, null,
                1, List.of(new TableColumn(0, "h", "h", null)),
                List.of(new TableRow(0, 1, TableRow.RowType.HEADER,
                                List.of(TableCell.text(0, 0, "h", 1, null)), 1, 0.5, List.of()),
                        new TableRow(1, 2, TableRow.RowType.DATA, List.of(longCell), 1, 0.5,
                                List.of())),
                0.5, List.of(), "poi-docx-1");
        TableProperties small = new TableProperties();
        small.setEnabled(true);
        small.setMaxCellChars(10);
        JdbcTablePersistenceService narrow = new JdbcTablePersistenceService(jdbc,
                new DataSourceTransactionManager(dataSource), small, new ObjectMapper(),
                analyzer(jdbc));

        TablePersistenceService.TablePersistResult result = narrow.replace(100L,
                extraction(block));

        assertThat(jdbc.queryForObject(
                "SELECT CHAR_LENGTH(value_text) FROM document_table_cell"
                        + " WHERE table_id = ? AND row_index = 1",
                Integer.class, result.tableIds().get(0))).isEqualTo(10);
    }

    /**
     * H1 端到端：真实含 gridSpan 的 docx 走提取 + 落库，必须成功（无 DuplicateKey），
     * 且每个逻辑行内 colIndex 唯一。
     */
    @Test
    void docxGridSpanTablePersistsWithoutDuplicateKey() throws Exception {
        org.apache.poi.xwpf.usermodel.XWPFDocument word =
                new org.apache.poi.xwpf.usermodel.XWPFDocument();
        org.apache.poi.xwpf.usermodel.XWPFTable table = word.createTable(2, 3);
        table.getRow(0).removeCell(1);
        org.apache.poi.xwpf.usermodel.XWPFTableCell merged = table.getRow(0).getCell(0);
        var tcPr = merged.getCTTc().isSetTcPr() ? merged.getCTTc().getTcPr()
                : merged.getCTTc().addNewTcPr();
        tcPr.addNewGridSpan().setVal(java.math.BigInteger.valueOf(2));
        merged.setText("汇总");
        table.getRow(0).getCell(1).setText("金额");
        table.getRow(1).getCell(0).setText("甲");
        table.getRow(1).getCell(1).setText("100");
        table.getRow(1).getCell(2).setText("备注");
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        word.write(out);
        word.close();
        byte[] bytes = out.toByteArray();

        TableProperties props = new TableProperties();
        props.setEnabled(true);
        DocxTableExtractor extractor = new DocxTableExtractor(props);
        TableExtractionResult extraction = extractor.extract(
                new java.io.ByteArrayInputStream(bytes),
                new TableExtractContext(1L, 100L, "docx", "a.docx", "Asia/Shanghai",
                        System.currentTimeMillis() + 30_000L));

        TablePersistenceService.TablePersistResult result = persistence.replace(100L, extraction);

        // 该 fixture 的「汇总」列表头不在字典里 → 列需人工确认，表/文档状态是 REVIEW/PARTIAL（不是失败）
        assertThat(result.status()).isIn("EXTRACTED", "PARTIAL", "REVIEW");
        assertThat(result.tableIds()).hasSize(1);
        long tableId = result.tableIds().get(0);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM document_table_cell"
                + " WHERE table_id = ?", Integer.class, tableId)).isEqualTo(6);
        java.util.List<java.util.Map<String, Object>> cellRows =
                jdbc.queryForList("SELECT row_index, col_index, is_merged, merge_col_span"
                        + " FROM document_table_cell WHERE table_id = ?"
                        + " ORDER BY row_index, col_index", tableId);
        java.util.Map<Integer, java.util.List<Integer>> byRow = new java.util.LinkedHashMap<>();
        for (var row : cellRows) {
            int rowIndex = ((Number) row.get("row_index")).intValue();
            int colIndex = ((Number) row.get("col_index")).intValue();
            byRow.computeIfAbsent(rowIndex, k -> new java.util.ArrayList<>()).add(colIndex);
        }
        assertThat(byRow.get(0)).as("H1：横合并展开后列号必须唯一").containsExactly(0, 1, 2);
        assertThat(byRow.get(1)).containsExactly(0, 1, 2);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM document_table_cell"
                + " WHERE table_id = ? AND is_merged = 1", Integer.class, tableId)).isEqualTo(2);
    }

    /**
     * P1-1 端到端：花名册形态（班级/姓名/金额可用 + 备注X 待确认）→ 表 PARTIAL、table_count 计数、
     * 文档 PARTIAL + COLUMN_REVIEW；semantic_group 有 DIM/MEASURE 而不是全 None。
     */
    @Test
    void rosterTableWithReviewColumnIsPartialAndCounted() {
        String[] headers = {"班级", "姓名", "金额", "神秘列Z"};
        List<TableColumn> columns = new java.util.ArrayList<>();
        for (int c = 0; c < headers.length; c++) {
            columns.add(new TableColumn(c, headers[c], headers[c], null));
        }
        List<TableRow> rows = new java.util.ArrayList<>();
        List<TableCell> headerCells = new java.util.ArrayList<>();
        for (int c = 0; c < headers.length; c++) {
            headerCells.add(TableCell.text(0, c, headers[c], 1, null));
        }
        rows.add(new TableRow(0, 1, TableRow.RowType.HEADER, headerCells, headers.length, 0.5,
                List.of()));
        for (int r = 1; r <= 6; r++) {
            List<TableCell> cells = new java.util.ArrayList<>();
            cells.add(TableCell.text(r, 0, r % 2 == 0 ? "一班" : "二班", r + 1, null));
            cells.add(TableCell.text(r, 1, "学生" + r, r + 1, null));
            cells.add(new TableCell(r, 2, r + 1, null, String.valueOf(r * 100), null,
                    TableCell.CellType.NUMBER, BigDecimal.valueOf(r * 100L), null, null, false,
                    -1, -1, 1, 1, 0.5, List.of()));
            cells.add(TableCell.text(r, 3, "说明" + r, r + 1, null));
            rows.add(new TableRow(r, r + 1, TableRow.RowType.DATA, cells, headers.length, 0.5,
                    List.of()));
        }
        TableBlock roster = new TableBlock(0, "花名册", TableBlock.SourceType.DOCX, null, null,
                null, 1, columns, rows, 0.5, List.of(), "test");

        TablePersistenceService.TablePersistResult result = persistence.replace(100L,
                extraction(roster));

        assertThat(result.status()).isEqualTo("PARTIAL");
        assertThat(result.tableCount()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT status FROM document_table WHERE doc_id = 100",
                String.class)).isEqualTo("PARTIAL");
        assertThat(jdbc.queryForObject("SELECT table_count FROM document WHERE id = 100",
                Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT table_extract_warn FROM document WHERE id = 100",
                String.class)).contains("COLUMN_REVIEW");
        List<String> groups = jdbc.queryForList("SELECT semantic_group FROM document_table_column"
                + " WHERE table_id = (SELECT id FROM document_table WHERE doc_id = 100)"
                + " ORDER BY col_index", String.class);
        assertThat(groups).contains("DIM").contains("MEASURE");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM document_table_column c"
                + " JOIN document_table t ON t.id = c.table_id"
                + " WHERE t.doc_id = 100 AND c.needs_review = 1", Integer.class)).isEqualTo(1);
    }
}