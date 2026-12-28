package com.example.ragagent.manage.admin.table.tool;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.PrintWriter;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.logging.Logger;

import javax.sql.DataSource;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import com.example.ragagent.manage.admin.table.ColumnAnalysisService;
import com.example.ragagent.manage.admin.table.ColumnDictionary;
import com.example.ragagent.manage.admin.table.JdbcTablePersistenceService;
import com.example.ragagent.manage.admin.table.TableBlock;
import com.example.ragagent.manage.admin.table.TableCardRepository;
import com.example.ragagent.manage.admin.table.TableCell;
import com.example.ragagent.manage.admin.table.TableColumn;
import com.example.ragagent.manage.admin.table.TableDictionaryProperties;
import com.example.ragagent.manage.admin.table.TableExtractionResult;
import com.example.ragagent.manage.admin.table.TablePersistenceService.TablePersistResult;
import com.example.ragagent.manage.admin.table.TableProperties;
import com.example.ragagent.manage.admin.table.TableRow;
import com.example.ragagent.manage.admin.table.TableSearchService;
import com.example.ragagent.manage.admin.table.tool.TableToolQueryService.GroupResult;
import com.example.ragagent.manage.admin.table.tool.TableToolQueryService.RowPage;

import tools.jackson.databind.ObjectMapper;

/**
 * 只读 SQL 层 + 工具端到端（隔离 MySQL schema）：跨库/状态/列级权限、类型渲染、filter 全 op、
 * 聚合/去重/截断、注入拒绝、**捕获 SQL 全 SELECT 且无写语句**。
 */
class TableToolQueryServiceDbTest {

    private static final java.util.concurrent.ExecutorService SEARCH_KB_POOL =
            java.util.concurrent.Executors.newFixedThreadPool(2);
    private static final org.springframework.core.task.AsyncTaskExecutor SEARCH_KB_EXECUTOR =
            new org.springframework.core.task.support.TaskExecutorAdapter(SEARCH_KB_POOL);

    /** 每次运行独立 schema：进程号 + 运行序号，避免并发/残留进程撞主键或 DROP 竞争。 */
    private static final String DB = "table_b1_tool_" + ProcessHandle.current().pid() + "_"
            + Integer.toHexString((int) (System.nanoTime() & 0xFFFFFF));
    private static final String SERVER = "jdbc:mysql://127.0.0.1:3306/"
            + "?useUnicode=true&characterEncoding=utf8&serverTimezone=Asia/Shanghai"
            + "&allowPublicKeyRetrieval=true&useSSL=false";
    private static final String URL = "jdbc:mysql://127.0.0.1:3306/" + DB
            + "?useUnicode=true&characterEncoding=utf8&serverTimezone=Asia/Shanghai"
            + "&allowPublicKeyRetrieval=true&useSSL=false";

    private static final long TABLE_ID = 1001L;
    private static final ToolContext CTX = new ToolContext(1L, 7L, "s1");
    /** 种子单元格 id 去重守卫：复用 id 时立刻失败，而不是撞 MySQL 主键。 */
    private static final Set<Long> USED_CELL_IDS = new HashSet<>();

    private static RecordingDataSource dataSource;
    /** 不走录制代理的模板：给落库用例写数据，避免污染只读 SQL 断言。 */
    private static DriverManagerDataSource migrateDs;
    private static JdbcTemplate plainJdbc;
    private static TableToolQueryService queryService;
    private static TableToolProperties props;
    private static ToolDispatcher dispatcher;

    @BeforeAll
    static void migrateAndSeed() throws Exception {
        try (Connection conn = DriverManager.getConnection(SERVER, "root", "root");
             Statement st = conn.createStatement()) {
            st.execute("DROP DATABASE IF EXISTS `" + DB + "`");
            st.execute("CREATE DATABASE `" + DB + "` DEFAULT CHARACTER SET utf8mb4");
        }
        DriverManagerDataSource ds = new DriverManagerDataSource(URL, "root", "root");
        Flyway.configure().dataSource(ds).locations("classpath:db/migration")
                .cleanDisabled(true).load().migrate();
        migrateDs = ds;
        plainJdbc = new JdbcTemplate(ds);
        JdbcTemplate seed = plainJdbc;
        seedData(seed);

        dataSource = new RecordingDataSource(new DriverManagerDataSource(URL, "root", "root"));
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        TableCardRepository repository = new TableCardRepository(jdbc);
        props = enabledProps();
        queryService = new TableToolQueryService(jdbc, repository, props);
        dispatcher = dispatcher(props, repository, jdbc);
    }

    @AfterAll
    static void dropSchema() {
        SEARCH_KB_POOL.shutdownNow();
        try (Connection conn = DriverManager.getConnection(SERVER, "root", "root");
             Statement st = conn.createStatement()) {
            st.execute("DROP DATABASE IF EXISTS `" + DB + "`");
        } catch (SQLException ignored) {
            // 清理失败不掩盖用例结论（唯一库名保证不影响下一次运行）
        }
    }

    private static TableToolProperties enabledProps() {
        TableToolProperties properties = new TableToolProperties();
        properties.setEnabled(true);
        properties.setKbAllowlist(List.of(1L));
        return properties;
    }

    private static ToolDispatcher dispatcher(TableToolProperties properties,
                                             TableCardRepository repository, JdbcTemplate jdbc) {
        TableSearchService search = mock(TableSearchService.class);
        when(search.searchTables(anyLong(), anyString(), anyInt())).thenReturn(List.of());
        ResultTruncator truncator = new ResultTruncator(properties, new ObjectMapper());
        TableToolHandlers handlers = new TableToolHandlers(
                new TableToolQueryService(jdbc, repository, properties), repository,
                new TableDiscoveryService(search, repository), truncator, properties,
                mock(com.example.ragagent.manage.admin.recall.RecallService.class),
                SEARCH_KB_EXECUTOR);
        return new ToolDispatcher(properties, new ToolRegistry(properties), handlers,
                new ObjectMapper());
    }

    // ===== 行/列 =====

    @Test
    void rowsRenderTypedValuesWithRowCoordinates() {
        RowPage page = queryService.rows(CTX, TABLE_ID, List.of("班级", "学号", "金额", "日期"),
                List.of(), null, 10, 0);

        assertThat(page.columns()).extracting(TableToolQueryService.ColumnHeader::name)
                .containsExactly("班级", "学号", "金额", "日期");
        assertThat(page.rows()).hasSize(4);
        Map<String, Object> first = page.rows().get(0);
        assertThat(first.get("rowIndex")).isEqualTo(1);
        assertThat(first.get("sourceRowNo")).isEqualTo(1);
        assertThat(asList(first)).containsExactly("一年级三班", "003", new BigDecimal("120.5"),
                "2024-03-01");
        assertThat(asList(page.rows().get(1)).get(3)).isEqualTo("2024-03-02");
    }

    @Test
    void bigNumbersRenderAsStringsToKeepPrecision() {
        RowPage page = queryService.rows(CTX, TABLE_ID, List.of("大额"), List.of(), null, 1, 0);

        assertThat(asList(page.rows().get(0))).containsExactly("12345678901234567");
    }

    @Test
    void missingCellsRenderAsNull() {
        RowPage page = queryService.rows(CTX, TABLE_ID, List.of("备注"), List.of(), null, 10, 0);

        assertThat(asList(page.rows().get(0))).containsExactly("a");
        assertThat(asList(page.rows().get(1))).containsExactly((Object) null);
    }

    @Test
    void offsetAndLimitAreParameterizedAndBounded() {
        RowPage page = queryService.rows(CTX, TABLE_ID, List.of("学号"), List.of(), null, 1, 2);
        assertThat(asList(page.rows().get(0))).containsExactly("005");

        assertThatThrownBy(() -> queryService.rows(CTX, TABLE_ID, List.of("学号"), List.of(),
                null, 1, 1001))
                .isInstanceOf(ToolValidationException.class)
                .extracting(e -> ((ToolValidationException) e).code())
                .isEqualTo(ToolErrorCode.LIMIT_EXCEEDED);
    }

    @Test
    void orderingPutsNullsLastAndUsesRowIndexAsStableTieBreak() {
        RowPage byAmount = queryService.rows(CTX, TABLE_ID, List.of("金额"), List.of(),
                new ToolArgs.OrderBy("金额", "desc"), 10, 0);
        assertThat(byAmount.rows()).extracting(row -> row.get("rowIndex"))
                .containsExactly(4, 1, 3, 2);

        RowPage byRemark = queryService.rows(CTX, TABLE_ID, List.of("学号"), List.of(),
                new ToolArgs.OrderBy("备注", "asc"), 10, 0);
        assertThat(byRemark.rows()).extracting(row -> row.get("rowIndex"))
                .containsExactly(1, 3, 4, 2);
    }

    @Test
    void reviewAndEmptyColumnsCannotBeSelected() {
        assertThatThrownBy(() -> queryService.rows(CTX, TABLE_ID, List.of("审核列"), List.of(),
                null, 1, 0))
                .extracting(e -> ((ToolValidationException) e).code())
                .isEqualTo(ToolErrorCode.COLUMN_NOT_USABLE);
        assertThatThrownBy(() -> queryService.rows(CTX, TABLE_ID, List.of("空列"), List.of(),
                null, 1, 0))
                .extracting(e -> ((ToolValidationException) e).code())
                .isEqualTo(ToolErrorCode.COLUMN_NOT_USABLE);
    }

    @Test
    void ambiguousAndUnknownColumnsRejected() {
        assertThatThrownBy(() -> queryService.rows(CTX, 1005L, List.of("金额"), List.of(),
                null, 1, 0))
                .extracting(e -> ((ToolValidationException) e).code())
                .isEqualTo(ToolErrorCode.COLUMN_AMBIGUOUS);
        assertThatThrownBy(() -> queryService.rows(CTX, TABLE_ID, List.of("1=1"), List.of(),
                null, 1, 0))
                .extracting(e -> ((ToolValidationException) e).code())
                .isEqualTo(ToolErrorCode.COLUMN_NOT_FOUND);
    }

    // ===== 权限 =====

    @Test
    void crossKbAndMissingTablesLookTheSame() {
        assertThatThrownBy(() -> queryService.count(new ToolContext(2L, 7L, "s1"), TABLE_ID,
                List.of()))
                .extracting(e -> ((ToolValidationException) e).code())
                .isEqualTo(ToolErrorCode.TABLE_NOT_FOUND);
        assertThatThrownBy(() -> queryService.count(CTX, 999_999L, List.of()))
                .extracting(e -> ((ToolValidationException) e).code())
                .isEqualTo(ToolErrorCode.TABLE_NOT_FOUND);
    }

    @Test
    void unusableTablesRejected() {
        for (long tableId : List.of(1002L, 1006L)) {
            assertThatThrownBy(() -> queryService.count(CTX, tableId, List.of()))
                    .as(String.valueOf(tableId))
                    .extracting(e -> ((ToolValidationException) e).code())
                    .isEqualTo(ToolErrorCode.TABLE_NOT_USABLE);
        }
    }

    // ===== filter 全 op =====

    @Test
    void filterOpsProduceExpectedCounts() {
        assertThat(count(filter("班级", "eq", "一年级三班"))).isEqualTo(2);
        assertThat(count(filter("班级", "contains", "三班"))).isEqualTo(2);
        assertThat(count(filter("班级", "ne", "一年级三班"))).isEqualTo(2);
        assertThat(count(filter("学号", "in", List.of("003", "006")))).isEqualTo(2);
        assertThat(count(filter("金额", "gt", 100))).isEqualTo(3);
        assertThat(count(filter("金额", "eq", "120.5"))).isEqualTo(2);
        assertThat(count(filter("日期", "between", List.of("2024-03-01", "2024-03-31"))))
                .isEqualTo(2);
        assertThat(count(filter("日期", "gte", "2024-04-01"))).isEqualTo(2);
        assertThat(count(filter("大额", "is_null", null))).isEqualTo(3);
        assertThat(count(filter("大额", "not_null", null))).isEqualTo(1);
        assertThat(count(filter("班级", "eq", "一年级三班"),
                filter("金额", "gt", "100"))).isEqualTo(1);
    }

    @Test
    void booleanColumnsMatchAndRenderAllFourForms() {
        assertThat(count(filter("布尔", "eq", true))).isEqualTo(2);
        assertThat(count(filter("布尔", "eq", "是"))).isEqualTo(2);
        assertThat(count(filter("布尔", "eq", "TRUE"))).isEqualTo(2);
        assertThat(count(filter("布尔", "eq", false))).isEqualTo(2);
        assertThat(count(filter("布尔", "eq", "否"))).isEqualTo(2);
        assertThat(count(filter("布尔", "eq", "FALSE"))).isEqualTo(2);
        assertThat(count(filter("布尔", "in", List.of(true, false)))).isEqualTo(4);

        RowPage page = queryService.rows(CTX, TABLE_ID, List.of("布尔"), List.of(), null,
                10, 0);
        assertThat(asList(page.rows().get(0))).containsExactly(true);    // 是
        assertThat(asList(page.rows().get(1))).containsExactly(false);   // 否
        assertThat(asList(page.rows().get(2))).containsExactly(true);    // TRUE
        assertThat(asList(page.rows().get(3))).containsExactly(false);   // FALSE

        List<Object> distinct = queryService.distinct(CTX, TABLE_ID, "布尔", List.of(), 200);
        assertThat(distinct).containsExactly(false, true);

        ToolResult toolRows = dispatcher.execute(ToolRegistry.RANK_ROWS,
                ToolArgs.map("tableId", "1001", "orderBy", ToolArgs.map("column", "金额"),
                        "columns", List.of("布尔"), "limit", 4), CTX);
        assertThat(asList(rowsOf(toolRows).get(0))).containsExactly(false);   // 金额最高行=FALSE
    }

    @Test
    void dateEqCoversWholeDayEvenWhenCellHasTimeOfDay() {
        assertThat(count(filter("日期", "eq", "2024-03-01"))).isEqualTo(1);
        assertThat(count(filter("日期", "ne", "2024-03-01"))).isEqualTo(3);
        assertThat(count(filter("日期", "lte", "2024-03-01"))).isEqualTo(1);
        assertThat(count(filter("日期", "lt", "2024-03-02"))).isEqualTo(1);
        assertThat(count(filter("日期", "gt", "2024-03-01"))).isEqualTo(3);
        assertThat(count(filter("日期", "in",
                List.of("2024-03-01", "2024-04-02")))).isEqualTo(2);
    }

    /**
     * P1-1：docx/md 只产 TEXT 单元格；落库前必须按列 analysis.inferredType 补 value_num/value_date，
     * 否则金额求和/日期过滤/排名在真实文档上全空。
     */
    @Test
    void textCellsFromDocxMdAreTypedBeforePersistAndQueryable() {
        plainJdbc.update("""
                INSERT INTO document (id, kb_id, filename, ext, size_bytes, stored_path,
                  status, split_strategy, split_target_length, split_overlap,
                  split_heading_level, uploaded_by)
                VALUES (3, 1, 'typed.docx', 'docx', 1, 'p', 'SUCCESS',
                  'RECURSIVE_SEPARATOR', 500, 50, 2, 7)""");
        TableDictionaryProperties dictionaryProps = new TableDictionaryProperties();
        ColumnAnalysisService analysis = new ColumnAnalysisService(plainJdbc,
                new ColumnDictionary(dictionaryProps), dictionaryProps, List.of());
        JdbcTablePersistenceService persistence = new JdbcTablePersistenceService(plainJdbc,
                new DataSourceTransactionManager(migrateDs), new TableProperties(),
                new ObjectMapper(), analysis);

        TableBlock block = textBlock();
        TablePersistResult persisted = persistence.replace(3L, new TableExtractionResult(
                List.of(block), TableExtractionResult.Status.EXTRACTED, List.of(),
                block.nonEmptyCellCount(), 0, "md-1"));

        assertThat(persisted.tableIds()).hasSize(1);
        long tableId = persisted.tableIds().get(0);
        List<Map<String, Object>> columns = plainJdbc.queryForList(
                "SELECT col_index, inferred_type FROM document_table_column"
                        + " WHERE table_id = ? ORDER BY col_index", tableId);
        assertThat(columns).extracting(row -> row.get("inferred_type"))
                .containsExactly("TEXT", "MONEY", "DATE");

        assertThat(plainJdbc.queryForObject("SELECT COUNT(*) FROM document_table_cell"
                + " WHERE table_id = ? AND col_index = 1 AND value_num IS NOT NULL",
                Integer.class, tableId)).isEqualTo(4);
        assertThat(plainJdbc.queryForObject("SELECT COUNT(*) FROM document_table_cell"
                + " WHERE table_id = ? AND col_index = 2 AND value_date IS NOT NULL"
                + " AND value_epoch_ms IS NOT NULL", Integer.class, tableId)).isEqualTo(4);
        Map<String, Object> failed = plainJdbc.queryForMap(
                "SELECT value_type, warnings_json FROM document_table_cell"
                        + " WHERE table_id = ? AND col_index = 1 AND row_index = 5", tableId);
        assertThat(failed.get("value_type")).isEqualTo("TEXT");
        assertThat(String.valueOf(failed.get("warnings_json")))
                .contains("TYPE_PARSE_FAILED");

        List<GroupResult> sum = queryService.aggregate(CTX, tableId, "sum", "金额",
                List.of(), List.of(), 10);
        assertThat(sum).hasSize(1);
        assertThat((BigDecimal) sum.get(0).value()).isEqualByComparingTo("2480.5");
        assertThat(queryService.count(CTX, tableId, List.of(filter("金额", "gt", 100))))
                .isEqualTo(3);
        assertThat(queryService.count(CTX, tableId, List.of(filter("金额", "eq", "1200.5"))))
                .isEqualTo(1);
        RowPage ranked = queryService.rows(CTX, tableId, List.of("金额"), List.of(),
                new ToolArgs.OrderBy("金额", "desc"), 1, 0);
        assertThat(ranked.rows().get(0).get("rowIndex")).isEqualTo(1);
        assertThat(asList(ranked.rows().get(0))).containsExactly(new BigDecimal("1200.5"));
        assertThat(queryService.count(CTX, tableId, List.of(filter("日期", "eq", "2024-03-01"))))
                .isEqualTo(1);
    }

    private static TableBlock textBlock() {
        List<TableColumn> columns = List.of(
                new TableColumn(0, "姓名", "姓名", null),
                new TableColumn(1, "金额", "金额", null),
                new TableColumn(2, "日期", "日期", null));
        List<TableRow> rows = new ArrayList<>();
        List<TableCell> header = new ArrayList<>();
        for (int c = 0; c < 3; c++) {
            header.add(TableCell.text(0, c, columns.get(c).headerText(), 1, null));
        }
        rows.add(new TableRow(0, 1, TableRow.RowType.HEADER, header, 3, 0.9, List.of()));
        String[][] data = {
                {"张三", "1,200.50", "2024-03-01"},
                {"李四", "80元", "2024/3/2"},
                {"王五", "200", "2024年4月1日"},
                {"赵六", "1000", "2024-04-02"},
                {"钱七", "abc", "not-a-date"}};
        for (int r = 0; r < data.length; r++) {
            List<TableCell> cells = new ArrayList<>();
            for (int c = 0; c < 3; c++) {
                cells.add(TableCell.text(r + 1, c, data[r][c], r + 2, null));
            }
            rows.add(new TableRow(r + 1, r + 2, TableRow.RowType.DATA, cells, 3, 0.9,
                    List.of()));
        }
        return new TableBlock(0, "花名册", TableBlock.SourceType.DOCX, null, null, null, 1,
                columns, rows, 0.9, List.of(), "md-1");
    }

    @Test
    void rowsMatchIndependentSqlWithCitationCoordinates() {
        List<Map<String, Object>> expected = plainJdbc.queryForList(
                "SELECT r.row_index AS ri, r.source_row_no AS sn, c.value_text AS v"
                        + " FROM document_table_row r JOIN document_table_cell c"
                        + " ON c.row_id = r.id AND c.col_index = 2"
                        + " WHERE r.table_id = ? AND r.row_index >= 1 ORDER BY r.row_index",
                TABLE_ID);
        RowPage page = queryService.rows(CTX, TABLE_ID, List.of("学号"), List.of(), null, 50, 0);

        assertThat(page.rows()).hasSize(expected.size());
        for (int i = 0; i < expected.size(); i++) {
            Map<String, Object> want = expected.get(i);
            Map<String, Object> got = page.rows().get(i);
            assertThat(got.get("rowIndex")).isEqualTo(((Number) want.get("ri")).intValue());
            assertThat(got.get("sourceRowNo")).isEqualTo(((Number) want.get("sn")).intValue());
            assertThat(asList(got)).containsExactly(String.valueOf(want.get("v")));
        }
    }

    @Test
    void countMatchesIndependentSqlAndUsesDistinctRows() {
        Integer expected = plainJdbc.queryForObject(
                "SELECT COUNT(*) FROM document_table_row WHERE table_id = ? AND row_index >= 1",
                Integer.class, TABLE_ID);
        assertThat(queryService.count(CTX, TABLE_ID, List.of()))
                .isEqualTo(expected.longValue());
        assertThat(queryService.count(CTX, TABLE_ID,
                List.of(filter("班级", "eq", "一年级三班")))).isEqualTo(2L);
    }

    @Test
    void fiftyRowCapAndHasMorePaging() {
        ToolResult first = dispatcher.execute(ToolRegistry.GET_TABLE_ROWS,
                ToolArgs.map("tableId", "1010", "columns", List.of("姓名"), "limit", 50), CTX);
        assertThat(first.data()).containsEntry("returned", 50)
                .containsEntry("hasMore", true).containsEntry("truncated", true)
                .containsEntry("nextOffset", 50);
        assertThat(rowsOf(first).get(0).get("rowIndex")).isEqualTo(1);

        ToolResult second = dispatcher.execute(ToolRegistry.GET_TABLE_ROWS,
                ToolArgs.map("tableId", "1010", "columns", List.of("姓名"), "limit", 20,
                        "offset", 50), CTX);
        assertThat(second.data()).containsEntry("returned", 10)
                .containsEntry("hasMore", false).containsEntry("truncated", false);
        assertThat(second.data().get("nextOffset")).isNull();
        assertThat(rowsOf(second).get(0).get("rowIndex")).isEqualTo(51);
        assertThat(asList(rowsOf(second).get(0))).containsExactly("人51");
    }

    @Test
    void mergedCellsRenderSameValueWithDistinctCoordinates() {
        ToolResult result = dispatcher.execute(ToolRegistry.GET_TABLE_ROWS,
                ToolArgs.map("tableId", "1011", "columns", List.of("甲", "乙")), CTX);

        Map<String, Object> row = rowsOf(result).get(0);
        assertThat(row.get("rowIndex")).isEqualTo(1);
        assertThat(row.get("sourceRowNo")).isEqualTo(1);
        assertThat(asList(row)).containsExactly("合并值", "合并值");
    }

    @Test
    void lookupKeepsHasMoreButNoNextOffset() {
        ToolResult result = dispatcher.execute(ToolRegistry.LOOKUP_ROW,
                ToolArgs.map("tableId", "1012", "column", "班级", "value", "重复班",
                        "columns", List.of("班级")), CTX);

        assertThat(result.data()).containsEntry("returned", 5)
                .containsEntry("hasMore", true);
        // lookup schema 无 offset、handler 固定 offset=0：nextOffset 不可执行，必须 null
        assertThat(result.data().get("nextOffset")).isNull();
        assertThat(result.meta().rows()).isEqualTo(5);
    }

    @Test
    void rowToolLogsNeverContainCellValues() {
        ch.qos.logback.classic.Logger logger =
                (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(
                        ToolDispatcher.class);
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>
                appender = new ch.qos.logback.core.read.ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            dispatcher.execute(ToolRegistry.GET_TABLE_ROWS,
                    ToolArgs.map("tableId", "1001", "columns", List.of("姓名", "学号"),
                            "limit", 1), CTX);
        } finally {
            logger.detachAppender(appender);
        }

        String logs = appender.list.stream()
                .map(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage)
                .collect(java.util.stream.Collectors.joining("\n"));
        assertThat(logs).contains("toolName=get_table_rows")
                .contains("rows=1").contains("cells=2");
        assertThat(logs).doesNotContain("张三", "003", "一年级三班", "姓名");
    }

    @Test
    void emptyTableCountsZero() {
        assertThat(queryService.count(CTX, 1004L, List.of())).isZero();
        RowPage page = queryService.rows(CTX, 1004L, List.of("班级"), List.of(), null, 10, 0);
        assertThat(page.rows()).isEmpty();
    }

    @Test
    void invalidFiltersNeverReachSql() {
        assertThatThrownBy(() -> count(filter("班级", "OR 1=1", "x")))
                .extracting(e -> ((ToolValidationException) e).code())
                .isEqualTo(ToolErrorCode.INVALID_ARGUMENT);
        assertThatThrownBy(() -> count(filter("审核列", "eq", "x")))
                .extracting(e -> ((ToolValidationException) e).code())
                .isEqualTo(ToolErrorCode.COLUMN_NOT_USABLE);
        assertThatThrownBy(() -> queryService.rows(CTX, TABLE_ID, List.of("金额"), List.of(),
                new ToolArgs.OrderBy("金额) DESC --", "asc"), 1, 0))
                .extracting(e -> ((ToolValidationException) e).code())
                .isEqualTo(ToolErrorCode.COLUMN_NOT_FOUND);
        assertThatThrownBy(() -> queryService.rows(CTX, TABLE_ID, List.of("金额"), List.of(),
                new ToolArgs.OrderBy("金额", "asc; DROP TABLE document_table"), 1, 0))
                .extracting(e -> ((ToolValidationException) e).code())
                .isEqualTo(ToolErrorCode.INVALID_ARGUMENT);

        for (String sql : dataSource.sqls) {
            assertThat(sql).doesNotContain("1=1", "DROP", "DESC --", "OR 1");
        }
    }

    // ===== 聚合/去重 =====

    @Test
    void aggregateCountSumAvgMinMax() {
        List<GroupResult> count = queryService.aggregate(CTX, TABLE_ID, "count", null,
                List.of("班级"), List.of(), 20);
        assertThat(count).hasSize(2);
        assertThat(count.get(0).keys()).containsExactly("一年级三班");
        assertThat(count.get(0).value()).isEqualTo(2L);
        assertThat(count.get(1).value()).isEqualTo(2L);

        List<GroupResult> sum = queryService.aggregate(CTX, TABLE_ID, "sum", "金额",
                List.of("班级"), List.of(), 20);
        assertThat(sum.get(0).value()).isEqualTo(new BigDecimal("200.5"));
        assertThat(sum.get(1).value()).isEqualTo(new BigDecimal("320.5"));

        List<GroupResult> avg = queryService.aggregate(CTX, TABLE_ID, "avg", "金额",
                List.of("班级"), List.of(), 20);
        assertThat((BigDecimal) avg.get(0).value())
                .isEqualByComparingTo(new BigDecimal("100.25"));

        List<GroupResult> max = queryService.aggregate(CTX, TABLE_ID, "max", "金额",
                List.of("班级"), List.of(), 20);
        assertThat(max.get(1).value()).isEqualTo(new BigDecimal("200"));
        List<GroupResult> min = queryService.aggregate(CTX, TABLE_ID, "min", "金额",
                List.of("班级"), List.of(), 20);
        assertThat(min.get(0).value()).isEqualTo(new BigDecimal("80"));
    }

    @Test
    void aggregateWithoutGroupByReturnsSingleRow() {
        List<GroupResult> result = queryService.aggregate(CTX, TABLE_ID, "count", null,
                List.of(), List.of(), 20);
        assertThat(result).hasSize(1);
        assertThat(result.get(0).keys()).isEmpty();
        assertThat(result.get(0).value()).isEqualTo(4L);
    }

    @Test
    void aggregateGroupByTwoColumnsAndLimits() {
        List<GroupResult> result = queryService.aggregate(CTX, TABLE_ID, "count", null,
                List.of("班级", "学号"), List.of(), 20);
        assertThat(result).hasSize(4);

        assertThatThrownBy(() -> queryService.aggregate(CTX, TABLE_ID, "count", null,
                List.of("班级", "学号", "金额"), List.of(), 20))
                .extracting(e -> ((ToolValidationException) e).code())
                .isEqualTo(ToolErrorCode.INVALID_ARGUMENT);
        assertThatThrownBy(() -> queryService.aggregate(CTX, TABLE_ID, "sum", "班级",
                List.of(), List.of(), 20))
                .extracting(e -> ((ToolValidationException) e).code())
                .isEqualTo(ToolErrorCode.TYPE_MISMATCH);
    }

    @Test
    void aggregateMatchesIndependentSqlAndKeepsNullGroupKeys() {
        List<GroupResult> sum = queryService.aggregate(CTX, 1013L, "sum", "金额",
                List.of("班级"), List.of(), 20);
        List<Map<String, Object>> expected = plainJdbc.queryForList(
                "SELECT g.value_text AS k, SUM(v.value_num) AS s FROM document_table_row r"
                        + " LEFT JOIN document_table_cell g ON g.row_id = r.id"
                        + " AND g.col_index = 0"
                        + " LEFT JOIN document_table_cell v ON v.row_id = r.id"
                        + " AND v.col_index = 1"
                        + " WHERE r.table_id = ? AND r.row_index >= 1 GROUP BY k ORDER BY k",
                1013L);
        assertThat(sum).hasSize(2);
        assertThat(sum.get(0).keys()).containsExactly((Object) null);
        assertThat((BigDecimal) sum.get(0).value())
                .isEqualByComparingTo((BigDecimal) expected.get(0).get("s"));
        assertThat(sum.get(1).keys()).containsExactly("甲");
        assertThat((BigDecimal) sum.get(1).value()).isEqualByComparingTo("40");

        List<GroupResult> count = queryService.aggregate(CTX, 1013L, "count", null,
                List.of("班级"), List.of(), 20);
        assertThat(count.get(0).keys()).containsExactly((Object) null);
        assertThat(count.get(0).value()).isEqualTo(1L);
        assertThat(count.get(1).value()).isEqualTo(2L);

        List<GroupResult> avg = queryService.aggregate(CTX, 1013L, "avg", "金额",
                List.of("班级"), List.of(), 20);
        BigDecimal expectedAvg = plainJdbc.queryForObject(
                "SELECT AVG(value_num) FROM document_table_cell WHERE table_id = 1013"
                        + " AND col_index = 1 AND row_id = 6302", BigDecimal.class);
        assertThat((BigDecimal) avg.get(0).value()).isEqualByComparingTo(expectedAvg);
    }

    @Test
    void aggregateRejectsNonGroupableColumns() {
        for (String column : List.of("金额", "备注")) {
            assertThatThrownBy(() -> queryService.aggregate(CTX, TABLE_ID, "count", null,
                    List.of(column), List.of(), 20))
                    .as(column)
                    .extracting(e -> ((ToolValidationException) e).code())
                    .isEqualTo(ToolErrorCode.COLUMN_NOT_USABLE);
        }
    }

    @Test
    void aggregateLimitSetsTruncatedWithoutDumpingRows() {
        ToolResult result = dispatcher.execute(ToolRegistry.AGGREGATE_TABLE,
                ToolArgs.map("tableId", "1001", "metric", "count", "groupBy",
                        List.of("班级"), "limit", 1), CTX);

        assertThat(result.data()).containsEntry("returned", 1)
                .containsEntry("truncated", true);
        assertThat(result.data()).doesNotContainKeys("rows", "values");
        assertThat(result.meta().rows()).isEqualTo(1);
    }

    @Test
    void aggregateStopsOnExhaustedBudgetBeforeSql() {
        int before = dataSource.sqls.size();
        long[] now = {0L};
        ToolBudget expired = new ToolBudget(4, 8_000L, 1_500L, () -> now[0]);
        now[0] = 8_000L;

        ToolResult blocked = dispatcher.execute(ToolRegistry.AGGREGATE_TABLE,
                ToolArgs.map("tableId", "1001", "metric", "count", "groupBy",
                        List.of("班级")), CTX, expired);

        assertThat(blocked.errorCode()).isEqualTo(ToolErrorCode.BUDGET_EXCEEDED);
        assertThat(dataSource.sqls.size()).isEqualTo(before);
    }

    @Test
    void aggregateLogsDoNotContainGroupKeys() {
        ch.qos.logback.classic.Logger logger =
                (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(
                        ToolDispatcher.class);
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>
                appender = new ch.qos.logback.core.read.ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            dispatcher.execute(ToolRegistry.AGGREGATE_TABLE,
                    ToolArgs.map("tableId", "1001", "metric", "count", "groupBy",
                            List.of("班级")), CTX);
        } finally {
            logger.detachAppender(appender);
        }
        String logs = appender.list.stream()
                .map(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage)
                .collect(java.util.stream.Collectors.joining("\n"));
        assertThat(logs).contains("toolName=aggregate_table");
        assertThat(logs).doesNotContain("一年级三班", "一年级四班", "班级");
    }

    @Test
    void distinctMatchesIndependentSqlWithFilters() {
        List<Object> filtered = queryService.distinct(CTX, TABLE_ID, "班级",
                List.of(filter("金额", "gt", 150)), 200);
        List<Object> expected = plainJdbc.queryForList(
                        "SELECT DISTINCT d.value_text AS v FROM document_table_row r"
                                + " JOIN document_table_cell d ON d.row_id = r.id"
                                + " AND d.col_index = 0 WHERE r.table_id = ?"
                                + " AND r.row_index >= 1 AND EXISTS (SELECT 1 FROM"
                                + " document_table_cell f WHERE f.row_id = r.id"
                                + " AND f.col_index = 3 AND f.value_num > 150) ORDER BY v",
                        TABLE_ID).stream().map(row -> row.get("v")).toList();

        assertThat(filtered).containsExactly("一年级四班");
        assertThat(filtered).isEqualTo(expected);
    }

    @Test
    void dateRenderingIsConsistentAcrossRowsDistinctAndAggregate() {
        assertThat(queryService.distinct(CTX, 1014L, "日期", List.of(), 200))
                .containsExactly("2024-03-01", "2024-03-02");
        RowPage dateRows = queryService.rows(CTX, 1014L, List.of("日期"), List.of(), null, 10, 0);
        assertThat(asList(dateRows.rows().get(0))).containsExactly("2024-03-01");
        assertThat(queryService.aggregate(CTX, 1014L, "min", "日期", List.of(), List.of(), 10)
                .get(0).value()).isEqualTo("2024-03-01");
        assertThat(queryService.aggregate(CTX, 1014L, "max", "日期", List.of(), List.of(), 10)
                .get(0).value()).isEqualTo("2024-03-02");

        assertThat(queryService.distinct(CTX, 1014L, "时间", List.of(), 200))
                .containsExactly("2024-03-01T14:30", "2024-03-02T09:05");
        RowPage timeRows = queryService.rows(CTX, 1014L, List.of("时间"), List.of(), null, 10, 0);
        assertThat(asList(timeRows.rows().get(0))).containsExactly("2024-03-01T14:30");
        assertThat(queryService.aggregate(CTX, 1014L, "min", "时间", List.of(), List.of(), 10)
                .get(0).value()).isEqualTo("2024-03-01T14:30");

        // 直接锁 LocalDateTime 分支（MIN/MAX(date) 在部分驱动直接返回 LocalDateTime）
        LocalDateTime value = LocalDateTime.of(2024, 3, 1, 14, 30);
        assertThat(TableToolQueryService.renderRaw(value, "DATE")).isEqualTo("2024-03-01");
        assertThat(TableToolQueryService.renderRaw(value, "DATETIME"))
                .isEqualTo("2024-03-01T14:30");
    }

    @Test
    void distinctValuesRespectLimitAndTruncation() {
        List<Object> all = queryService.distinct(CTX, TABLE_ID, "班级", List.of(), 200);
        assertThat(all).containsExactly("一年级三班", "一年级四班");

        List<Object> limited = queryService.distinct(CTX, TABLE_ID, "班级", List.of(), 1);
        assertThat(limited).hasSize(2);   // 查询层多取 1 个用于判截断
    }

    // ===== 工具端到端 =====

    @Test
    void dispatcherRunsRowToolsAndCapsTruncation() {
        ToolResult rows = dispatcher.execute(ToolRegistry.GET_TABLE_ROWS,
                ToolArgs.map("tableId", "1001", "columns", List.of("班级", "姓名"), "limit", 2),
                CTX);
        assertThat(rows.ok()).isTrue();
        assertThat(rows.data()).containsEntry("returned", 2).containsEntry("truncated", false);
        assertThat(rows.meta().rows()).isEqualTo(2);
        assertThat(rows.meta().cells()).isEqualTo(4);

        ToolResult count = dispatcher.execute(ToolRegistry.COUNT_TABLE_ROWS,
                ToolArgs.map("tableId", "1001"), CTX);
        assertThat(count.data()).containsEntry("count", 4L);

        ToolResult lookup = dispatcher.execute(ToolRegistry.LOOKUP_ROW,
                ToolArgs.map("tableId", "1001", "column", "学号", "value", "003",
                        "columns", List.of("姓名")), CTX);
        assertThat(lookup.data()).containsEntry("returned", 1);
        assertThat(asList(rowOf(lookup))).containsExactly("张三");

        ToolResult rank = dispatcher.execute(ToolRegistry.RANK_ROWS,
                ToolArgs.map("tableId", "1001", "orderBy", ToolArgs.map("column", "金额"),
                        "columns", List.of("姓名", "金额"), "limit", 2), CTX);
        assertThat(rank.data()).containsEntry("returned", 2)
                .containsEntry("hasMore", true);
        assertThat(rank.data().get("nextOffset")).isNull();
        List<Map<String, Object>> rankRows = rowsOf(rank);
        assertThat(rankRows.get(0).get("rowIndex")).isEqualTo(4);
        assertThat(asList(rankRows.get(0))).containsExactly("赵六", new BigDecimal("200"));
    }

    @Test
    void dispatcherReturnsSchemaAndDistinctAndAggregate() {
        ToolResult schema = dispatcher.execute(ToolRegistry.GET_TABLE_SCHEMA,
                ToolArgs.map("tableId", "1001"), CTX);
        List<Map<String, Object>> columns = listOfMaps(schema.data().get("columns"));
        assertThat(columns).hasSize(10);
        assertThat(columns.get(8)).containsEntry("name", "审核列")
                .containsEntry("needsReview", true);

        ToolResult distinct = dispatcher.execute(ToolRegistry.DISTINCT_VALUES,
                ToolArgs.map("tableId", "1001", "column", "班级", "limit", 1), CTX);
        assertThat(distinct.data()).containsEntry("truncated", true);
        assertThat(distinct.data()).containsEntry("returned", 1);

        ToolResult aggregate = dispatcher.execute(ToolRegistry.AGGREGATE_TABLE,
                ToolArgs.map("tableId", "1001", "metric", "count", "groupBy",
                        List.of("班级")), CTX);
        assertThat(aggregate.data()).containsEntry("returned", 2);
    }

    @Test
    void dispatcherSearchTablesFallsBackToDbExact() {
        ToolResult result = dispatcher.execute(ToolRegistry.SEARCH_TABLES,
                ToolArgs.map("query", "一年级三班", "topK", 5), CTX);

        assertThat(result.ok()).isTrue();
        List<Map<String, Object>> tables = listOfMaps(result.data().get("tables"));
        assertThat(tables).isNotEmpty();
        assertThat(tables.get(0)).containsEntry("tableId", "1001")
                .containsEntry("caption", "一年级三班花名册")
                .containsEntry("score", 0.85);
        assertThat(tables.get(0).toString()).doesNotContain("张三", "003");
    }

    @Test
    void dispatcherCrossKbErrorAndOffModeAreIsolated() {
        TableToolProperties both = enabledProps();
        both.setKbAllowlist(List.of(1L, 2L));
        ToolDispatcher bothDispatcher = dispatcher(both, new TableCardRepository(
                new JdbcTemplate(dataSource)), new JdbcTemplate(dataSource));
        ToolResult cross = bothDispatcher.execute(ToolRegistry.COUNT_TABLE_ROWS,
                ToolArgs.map("tableId", "1001"), new ToolContext(2L, 7L, "s1"));
        assertThat(cross.errorCode()).isEqualTo(ToolErrorCode.TABLE_NOT_FOUND);

        int before = dataSource.sqls.size();
        TableToolProperties off = new TableToolProperties();
        ToolDispatcher offDispatcher = dispatcher(off, new TableCardRepository(
                new JdbcTemplate(dataSource)), new JdbcTemplate(dataSource));
        ToolResult disabled = offDispatcher.execute(ToolRegistry.COUNT_TABLE_ROWS,
                ToolArgs.map("tableId", "1001"), CTX);
        assertThat(disabled.errorCode()).isEqualTo(ToolErrorCode.TOOL_DISABLED);
        assertThat(dataSource.sqls.size()).isEqualTo(before);
    }

    @Test
    void tighterBudgetsTruncateInsteadOfExportingWholeTable() {
        TableToolProperties tight = enabledProps();
        tight.setMaxRows(2);
        ToolDispatcher tightDispatcher = dispatcher(tight, new TableCardRepository(
                new JdbcTemplate(dataSource)), new JdbcTemplate(dataSource));
        ToolResult rows = tightDispatcher.execute(ToolRegistry.GET_TABLE_ROWS,
                ToolArgs.map("tableId", "1001", "columns", List.of("班级", "姓名")), CTX);
        assertThat(rows.data()).containsEntry("returned", 2).containsEntry("truncated", true);

        TableToolProperties cells = enabledProps();
        cells.setMaxCells(3);
        ToolDispatcher cellDispatcher = dispatcher(cells, new TableCardRepository(
                new JdbcTemplate(dataSource)), new JdbcTemplate(dataSource));
        ToolResult cellRows = cellDispatcher.execute(ToolRegistry.GET_TABLE_ROWS,
                ToolArgs.map("tableId", "1001", "columns", List.of("班级", "姓名")), CTX);
        assertThat(cellRows.data()).containsEntry("returned", 1)
                .containsEntry("truncated", true);
        assertThat(cellRows.meta().cells()).isEqualTo(2);
    }

    @Test
    void everyCapturedStatementIsReadOnlySelect() {
        // 单跑该用例时前面可能没有任何 SQL：本用例自己触发 4 类查询，避免顺序依赖
        queryService.rows(CTX, TABLE_ID, List.of("金额"), List.of(), null, 2, 0);
        queryService.count(CTX, TABLE_ID, List.of());
        queryService.distinct(CTX, TABLE_ID, "班级", List.of(), 10);
        queryService.aggregate(CTX, TABLE_ID, "count", null, List.of("班级"), List.of(), 10);

        assertThat(dataSource.sqls).isNotEmpty();
        for (String sql : dataSource.sqls) {
            String normalized = sql.strip().toUpperCase(java.util.Locale.ROOT);
            assertThat(normalized).as(sql).startsWith("SELECT");
            assertThat(normalized).as(sql)
                    .doesNotContain(" UPDATE ", " DELETE ", " INSERT ", " DROP ", " ALTER ",
                            " TRUNCATE ", " REPLACE INTO ");
        }
    }

    // ===== helpers =====

    private static long count(ToolFilter... filters) {
        return queryService.count(CTX, TABLE_ID, List.of(filters));
    }

    private static ToolFilter filter(String column, String op, Object value) {
        return new ToolFilter(column, op, value);
    }

    private static List<Object> asList(Map<String, Object> row) {
        Object values = row.get("values");
        assertThat(values).isInstanceOf(List.class);
        List<?> list = (List<?>) values;
        List<Object> out = new ArrayList<>(list.size());
        out.addAll(list);
        return out;
    }

    private static Map<String, Object> rowOf(ToolResult result) {
        return rowsOf(result).get(0);
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> rowsOf(ToolResult result) {
        return (List<Map<String, Object>>) result.data().get("rows");
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> listOfMaps(Object value) {
        return (List<Map<String, Object>>) value;
    }

    // ===== seed =====

    private static void seedData(JdbcTemplate jdbc) {
        jdbc.update("INSERT INTO knowledge_base (id, name, created_by) VALUES (1, 'kb', 7),"
                + " (2, 'kb2', 7)");
        for (long docId : List.of(1L, 2L)) {
            jdbc.update("""
                    INSERT INTO document (id, kb_id, filename, ext, size_bytes, stored_path,
                      status, split_strategy, split_target_length, split_overlap,
                      split_heading_level, uploaded_by)
                    VALUES (?, ?, 'a.docx', 'docx', 1, 'p', 'SUCCESS',
                      'RECURSIVE_SEPARATOR', 500, 50, 2, 7)""",
                    docId, docId);
        }

        insertTable(jdbc, TABLE_ID, 1, 1, 0, "一年级三班花名册", "EXTRACTED", 1, 10, 4);
        insertColumn(jdbc, TABLE_ID, 0, "班级", "班级", "TEXT", "DIM", false);
        insertColumn(jdbc, TABLE_ID, 1, "姓名", "姓名", "TEXT", "TEXT", false);
        insertColumn(jdbc, TABLE_ID, 2, "学号", "学号", "TEXT", "ID", false);
        insertColumn(jdbc, TABLE_ID, 3, "金额", "金额", "MONEY", "MEASURE", false);
        insertColumn(jdbc, TABLE_ID, 4, "日期", "日期", "DATE", "TIME", false);
        insertColumn(jdbc, TABLE_ID, 5, "备注", "备注", "TEXT", "TEXT", false);
        insertColumn(jdbc, TABLE_ID, 6, "空列", "空列", "EMPTY", "TEXT", false);
        insertColumn(jdbc, TABLE_ID, 7, "大额", "大额", "NUMBER", "MEASURE", false);
        insertColumn(jdbc, TABLE_ID, 8, "审核列", "审核列", "TEXT", "TEXT", true);
        insertColumn(jdbc, TABLE_ID, 9, "布尔", "布尔", "BOOL", "BOOL", false);

        long[] rowIds = {2001L, 2002L, 2003L, 2004L};
        for (int i = 0; i < rowIds.length; i++) {
            jdbc.update("INSERT INTO document_table_row (id, table_id, row_index,"
                    + " source_row_no, row_type) VALUES (?, ?, ?, ?, 'DATA')",
                    rowIds[i], TABLE_ID, i + 1, i + 1);
        }
        long cellId = 30000;
        cellId = cell(jdbc, cellId, rowIds[0], 1, 0, "一年级三班", null, null, "TEXT");
        cellId = cell(jdbc, cellId, rowIds[0], 1, 1, "张三", null, null, "TEXT");
        cellId = cell(jdbc, cellId, rowIds[0], 1, 2, "003", null, null, "TEXT");
        cellId = cell(jdbc, cellId, rowIds[0], 1, 3, "120.5", "120.50", null, "MONEY");
        cellId = cell(jdbc, cellId, rowIds[0], 1, 4, "2024-03-01 14:30", null,
                "2024-03-01T14:30:00", "DATE");
        cellId = cell(jdbc, cellId, rowIds[0], 1, 5, "a", null, null, "TEXT");
        cellId = cell(jdbc, cellId, rowIds[0], 1, 7, "12345678901234567",
                "12345678901234567", null, "NUMBER");
        cellId = cell(jdbc, cellId, rowIds[0], 1, 9, "是", null, null, "BOOL");

        cellId = cell(jdbc, cellId, rowIds[1], 2, 0, "一年级三班", null, null, "TEXT");
        cellId = cell(jdbc, cellId, rowIds[1], 2, 1, "李四", null, null, "TEXT");
        cellId = cell(jdbc, cellId, rowIds[1], 2, 2, "004", null, null, "TEXT");
        cellId = cell(jdbc, cellId, rowIds[1], 2, 3, "80", "80", null, "MONEY");
        cellId = cell(jdbc, cellId, rowIds[1], 2, 4, "2024-03-02", null,
                "2024-03-02T00:00:00", "DATE");
        cellId = cell(jdbc, cellId, rowIds[1], 2, 9, "否", null, null, "BOOL");

        cellId = cell(jdbc, cellId, rowIds[2], 3, 0, "一年级四班", null, null, "TEXT");
        cellId = cell(jdbc, cellId, rowIds[2], 3, 1, "王五", null, null, "TEXT");
        cellId = cell(jdbc, cellId, rowIds[2], 3, 2, "005", null, null, "TEXT");
        cellId = cell(jdbc, cellId, rowIds[2], 3, 3, "120.5", "120.50", null, "MONEY");
        cellId = cell(jdbc, cellId, rowIds[2], 3, 4, "2024-04-01", null,
                "2024-04-01T00:00:00", "DATE");
        cellId = cell(jdbc, cellId, rowIds[2], 3, 5, "c", null, null, "TEXT");
        cellId = cell(jdbc, cellId, rowIds[2], 3, 9, "TRUE", null, null, "BOOL");

        cellId = cell(jdbc, cellId, rowIds[3], 4, 0, "一年级四班", null, null, "TEXT");
        cellId = cell(jdbc, cellId, rowIds[3], 4, 1, "赵六", null, null, "TEXT");
        cellId = cell(jdbc, cellId, rowIds[3], 4, 2, "006", null, null, "TEXT");
        cellId = cell(jdbc, cellId, rowIds[3], 4, 3, "200", "200", null, "MONEY");
        cellId = cell(jdbc, cellId, rowIds[3], 4, 4, "2024-04-02", null,
                "2024-04-02T00:00:00", "DATE");
        cellId = cell(jdbc, cellId, rowIds[3], 4, 5, "d", null, null, "TEXT");
        cell(jdbc, cellId, rowIds[3], 4, 9, "FALSE", null, null, "BOOL");

        insertTable(jdbc, 1002L, 1, 1, 1, "全review表", "PARTIAL", 1, 1, 0);
        insertColumn(jdbc, 1002L, 0, "班级", "班级", "TEXT", "DIM", true);

        insertTable(jdbc, 1003L, 2, 2, 0, "跨库表", "EXTRACTED", 1, 1, 0);
        insertColumn(jdbc, 1003L, 0, "班级", "班级", "TEXT", "DIM", false);

        insertTable(jdbc, 1004L, 1, 1, 2, "空表", "EXTRACTED", 1, 1, 0);
        insertColumn(jdbc, 1004L, 0, "班级", "班级", "TEXT", "DIM", false);

        insertTable(jdbc, 1005L, 1, 1, 3, "歧义表", "EXTRACTED", 1, 2, 0);
        insertColumn(jdbc, 1005L, 0, "金额", "金额", "MONEY", "MEASURE", false);
        insertColumn(jdbc, 1005L, 1, "金额", "金额", "NUMBER", "MEASURE", false);

        insertTable(jdbc, 1006L, 1, 1, 4, "被拒表", "REJECTED", 1, 1, 0);
        insertColumn(jdbc, 1006L, 0, "班级", "班级", "TEXT", "DIM", false);

        // B3：60 行表（验证 ≤50 / hasMore / offset）
        insertTable(jdbc, 1010L, 1, 1, 5, "长名单", "EXTRACTED", 1, 1, 60);
        insertColumn(jdbc, 1010L, 0, "姓名", "姓名", "TEXT", "TEXT", false);
        for (int i = 1; i <= 60; i++) {
            long rowId = 6000L + i;
            jdbc.update("INSERT INTO document_table_row (id, table_id, row_index,"
                    + " source_row_no, row_type) VALUES (?, ?, ?, ?, 'DATA')",
                    rowId, 1010L, i, i);
            jdbc.update("INSERT INTO document_table_cell (id, table_id, row_id, row_index,"
                            + " col_index, value_text, value_type) VALUES (?, ?, ?, ?, 0, ?, 'TEXT')",
                    70000L + i, 1010L, rowId, i, "人" + i);
        }

        // B3：横向合并单元格展开（两个逻辑列同值、同 origin）
        insertTable(jdbc, 1011L, 1, 1, 6, "合并表", "EXTRACTED", 1, 2, 1);
        insertColumn(jdbc, 1011L, 0, "甲", "甲", "TEXT", "TEXT", false);
        insertColumn(jdbc, 1011L, 1, "乙", "乙", "TEXT", "TEXT", false);
        jdbc.update("INSERT INTO document_table_row (id, table_id, row_index, source_row_no,"
                + " row_type) VALUES (6101, 1011, 1, 1, 'DATA')");
        jdbc.update("""
                INSERT INTO document_table_cell (id, table_id, row_id, row_index, col_index,
                  value_text, value_type, is_merged, merge_origin_row, merge_origin_col,
                  merge_row_span, merge_col_span)
                VALUES (71001, 1011, 6101, 1, 0, '合并值', 'TEXT', 1, 1, 0, 1, 2),
                       (71002, 1011, 6101, 1, 1, '合并值', 'TEXT', 1, 1, 0, 1, 2)""");

        // B3：lookup 多命中（6 行同值 → 最多 5 行）
        insertTable(jdbc, 1012L, 1, 1, 7, "重复班表", "EXTRACTED", 1, 1, 6);
        insertColumn(jdbc, 1012L, 0, "班级", "班级", "TEXT", "DIM", false);
        for (int i = 1; i <= 6; i++) {
            long rowId = 6200L + i;
            jdbc.update("INSERT INTO document_table_row (id, table_id, row_index,"
                    + " source_row_no, row_type) VALUES (?, ?, ?, ?, 'DATA')",
                    rowId, 1012L, i, i);
            jdbc.update("INSERT INTO document_table_cell (id, table_id, row_id, row_index,"
                            + " col_index, value_text, value_type) VALUES (?, ?, ?, ?, 0, ?, 'TEXT')",
                    72000L + i, 1012L, rowId, i, "重复班");
        }

        // B4：缺组键单元格（row2 无班级）→ groupBy 必须出现 null 组
        insertTable(jdbc, 1013L, 1, 1, 8, "缺组表", "EXTRACTED", 1, 2, 3);
        insertColumn(jdbc, 1013L, 0, "班级", "班级", "TEXT", "DIM", false);
        insertColumn(jdbc, 1013L, 1, "金额", "金额", "MONEY", "MEASURE", false);
        long b4CellId = 73000;
        for (int i = 1; i <= 3; i++) {
            long rowId = 6300L + i;
            jdbc.update("INSERT INTO document_table_row (id, table_id, row_index,"
                    + " source_row_no, row_type) VALUES (?, ?, ?, ?, 'DATA')",
                    rowId, 1013L, i, i);
            if (i != 2) {
                jdbc.update("INSERT INTO document_table_cell (id, table_id, row_id,"
                                + " row_index, col_index, value_text, value_type)"
                                + " VALUES (?, ?, ?, ?, 0, '甲', 'TEXT')",
                        b4CellId++, 1013L, rowId, i);
            }
            jdbc.update("INSERT INTO document_table_cell (id, table_id, row_id, row_index,"
                            + " col_index, value_text, value_num, value_type)"
                            + " VALUES (?, ?, ?, ?, 1, ?, ?, 'MONEY')",
                    b4CellId++, 1013L, rowId, i, String.valueOf(i * 10),
                    new BigDecimal(i * 10));
        }

        // B4 P2：DATE/DATETIME 在 rows/distinct/min-max 三出口的一致渲染
        insertTable(jdbc, 1014L, 1, 1, 9, "日期表", "EXTRACTED", 1, 2, 2);
        insertColumn(jdbc, 1014L, 0, "日期", "日期", "DATE", "TIME", false);
        insertColumn(jdbc, 1014L, 1, "时间", "时间", "DATETIME", "TIME", false);
        long dateCellId = 74001;
        String[][] dateData = {{"2024-03-01", "2024-03-01T14:30:00"},
                {"2024-03-02", "2024-03-02T09:05:00"}};
        for (int i = 0; i < dateData.length; i++) {
            long rowId = 6401L + i;
            jdbc.update("INSERT INTO document_table_row (id, table_id, row_index,"
                    + " source_row_no, row_type) VALUES (?, ?, ?, ?, 'DATA')",
                    rowId, 1014L, i + 1, i + 1);
            jdbc.update("INSERT INTO document_table_cell (id, table_id, row_id, row_index,"
                            + " col_index, value_text, value_date, value_type)"
                            + " VALUES (?, ?, ?, ?, 0, ?, ?, 'DATE')",
                    dateCellId++, 1014L, rowId, i + 1, dateData[i][0],
                    Timestamp.valueOf(dateData[i][0] + " 00:00:00"));
            jdbc.update("INSERT INTO document_table_cell (id, table_id, row_id, row_index,"
                            + " col_index, value_text, value_date, value_type)"
                            + " VALUES (?, ?, ?, ?, 1, ?, ?, 'DATETIME')",
                    dateCellId++, 1014L, rowId, i + 1,
                    dateData[i][1].replace("T", " "),
                    Timestamp.valueOf(dateData[i][1].replace("T", " ")));
        }
    }

    private static void insertTable(JdbcTemplate jdbc, long id, long kbId, long docId,
                                    int index, String caption, String status,
                                    int headerRows, int columnCount, int dataRows) {
        jdbc.update("""
                INSERT INTO document_table (id, kb_id, doc_id, table_index, caption,
                  source_type, header_row_count, column_count, data_row_count, cell_count,
                  status, extractor_version, schema_version)
                VALUES (?, ?, ?, ?, ?, 'DOCX', ?, ?, ?, 1, ?, 't', 1)""",
                id, kbId, docId, index, caption, headerRows, columnCount, dataRows, status);
    }

    private static void insertColumn(JdbcTemplate jdbc, long tableId, int colIndex,
                                     String header, String normalized, String type,
                                     String group, boolean review) {
        jdbc.update("""
                INSERT INTO document_table_column (id, table_id, col_index, header_text,
                  normalized_name, inferred_type, semantic_group, needs_review,
                  dictionary_source)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'SEED')""",
                tableId * 100L + colIndex, tableId, colIndex, header, normalized, type, group,
                review ? 1 : 0);
    }

    private static long cell(JdbcTemplate jdbc, long cellId, long rowId, int rowIndex,
                             int colIndex, String text, String num, String date, String type) {
        if (!USED_CELL_IDS.add(cellId)) {
            throw new IllegalStateException("duplicate seed cell id " + cellId);
        }
        jdbc.update("""
                INSERT INTO document_table_cell (id, table_id, row_id, row_index, col_index,
                  value_text, value_num, value_date, value_type)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                cellId, TABLE_ID, rowId, rowIndex, colIndex, text,
                num == null ? null : new BigDecimal(num),
                date == null ? null : Timestamp.valueOf(LocalDateTime.parse(date)), type);
        return cellId + 1;
    }

    // ===== recording data source =====

    static final class RecordingDataSource implements DataSource {

        private final DataSource delegate;
        final List<String> sqls = Collections.synchronizedList(new ArrayList<>());

        RecordingDataSource(DataSource delegate) {
            this.delegate = delegate;
        }

        @Override
        public Connection getConnection() throws SQLException {
            return wrap(delegate.getConnection());
        }

        @Override
        public Connection getConnection(String username, String password) throws SQLException {
            return wrap(delegate.getConnection(username, password));
        }

        private Connection wrap(Connection connection) {
            return (Connection) Proxy.newProxyInstance(
                    Connection.class.getClassLoader(),
                    new Class<?>[] {Connection.class},
                    (proxy, method, args) -> {
                        if (method.getName().startsWith("prepareStatement")
                                && args != null && args.length > 0
                                && args[0] instanceof String sql) {
                            sqls.add(sql);
                        }
                        try {
                            return method.invoke(connection, args);
                        } catch (InvocationTargetException e) {
                            throw e.getCause();
                        }
                    });
        }

        @Override
        public PrintWriter getLogWriter() throws SQLException {
            return delegate.getLogWriter();
        }

        @Override
        public void setLogWriter(PrintWriter out) throws SQLException {
            delegate.setLogWriter(out);
        }

        @Override
        public void setLoginTimeout(int seconds) throws SQLException {
            delegate.setLoginTimeout(seconds);
        }

        @Override
        public int getLoginTimeout() throws SQLException {
            return delegate.getLoginTimeout();
        }

        @Override
        public Logger getParentLogger() {
            return Logger.getLogger("record");
        }

        @Override
        public <T> T unwrap(Class<T> iface) throws SQLException {
            return delegate.unwrap(iface);
        }

        @Override
        public boolean isWrapperFor(Class<?> iface) throws SQLException {
            return delegate.isWrapperFor(iface);
        }
    }
}