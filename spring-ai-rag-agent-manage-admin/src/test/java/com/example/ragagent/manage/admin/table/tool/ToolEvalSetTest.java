package com.example.ragagent.manage.admin.table.tool;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import com.example.ragagent.manage.admin.retrieval.TableLookupRouter;
import com.example.ragagent.manage.admin.table.TableCardRepository;
import com.example.ragagent.manage.admin.table.TableSearchService;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * B6 60/20 评测（gate 级，无云模型/无 app）：读 `docs/eval/tool-set-v1.json`，在隔离 schema 造
 * roster/contract/notes/empty/cross-kb/types/60rows fixtures，断言表题召回 ≥57/60、普通题误触发 0/20。
 *
 * <p>工具执行层的值正确性由 TableToolQueryServiceDbTest 覆盖；p95/成本需隔离 app 实例，本测试不测。</p>
 */
class ToolEvalSetTest {

    private static final String DB = "table_b6_eval_" + ProcessHandle.current().pid() + "_"
            + Integer.toHexString((int) (System.nanoTime() & 0xFFFFFF));
    private static final String SERVER = "jdbc:mysql://127.0.0.1:3306/"
            + "?useUnicode=true&characterEncoding=utf8&serverTimezone=Asia/Shanghai"
            + "&allowPublicKeyRetrieval=true&useSSL=false";
    private static final String URL = "jdbc:mysql://127.0.0.1:3306/" + DB
            + "?useUnicode=true&characterEncoding=utf8&serverTimezone=Asia/Shanghai"
            + "&allowPublicKeyRetrieval=true&useSSL=false";

    private static JdbcTemplate jdbc;
    private static ToolIntentGate gate;
    private static JsonNode dataset;

    @BeforeAll
    static void setUp() throws Exception {
        try (Connection conn = DriverManager.getConnection(SERVER, "root", "root");
             Statement st = conn.createStatement()) {
            st.execute("DROP DATABASE IF EXISTS `" + DB + "`");
            st.execute("CREATE DATABASE `" + DB + "` DEFAULT CHARACTER SET utf8mb4");
        }
        DriverManagerDataSource ds = new DriverManagerDataSource(URL, "root", "root");
        Flyway.configure().dataSource(ds).locations("classpath:db/migration")
                .cleanDisabled(true).load().migrate();
        jdbc = new JdbcTemplate(ds);
        seedFixtures();

        TableCardRepository repository = new TableCardRepository(jdbc);
        TableSearchService search = mock(TableSearchService.class);
        // 真 gate + 真 DB exact fallback：向量检索不可用（cards off）时靠 DB 精确/实体片段召回
        when(search.searchTables(anyLong(), anyString(), anyInt())).thenReturn(List.of());
        TableToolProperties props = new TableToolProperties();
        props.setEnabled(true);
        props.setKbAllowlist(List.of(1L));
        TableLookupRouter router = mock(TableLookupRouter.class);
        when(router.route(anyString())).thenReturn(new TableLookupRouter.Route(false, null));
        @SuppressWarnings("unchecked")
        ObjectProvider<ToolIntentClassifier> classifiers = mock(ObjectProvider.class);
        when(classifiers.getIfAvailable()).thenReturn(null);
        gate = new ToolIntentGate(props, repository,
                new TableDiscoveryService(search, repository), router, classifiers);
        dataset = new ObjectMapper().readTree(datasetPath());
    }

    @AfterAll
    static void dropSchema() {
        try (Connection conn = DriverManager.getConnection(SERVER, "root", "root");
             Statement st = conn.createStatement()) {
            st.execute("DROP DATABASE IF EXISTS `" + DB + "`");
        } catch (SQLException ignored) {
            // 唯一库名保证不影响下一次
        }
    }

    @Test
    void sixtyTableQuestionsMeetRecallTarget() {
        List<String> missed = new ArrayList<>();
        Map<String, Integer> categories = new LinkedHashMap<>();
        for (JsonNode item : dataset.path("table_questions")) {
            String question = item.path("question").asString();
            categories.merge(item.path("category").asString(), 1, Integer::sum);
            GateDecision decision = gate.evaluate(question, new ToolContext(1L, 7L, "eval"));
            if (decision == null || !decision.isTool()) {
                missed.add(item.path("id").asString() + ":" + question + " rule="
                        + (decision == null ? "null" : decision.rule()));
            }
        }
        int total = dataset.path("table_questions").size();
        assertThat(total).isEqualTo(60);
        assertThat(categories).containsEntry("count", 15).containsEntry("aggregate", 10)
                .containsEntry("rank", 8).containsEntry("lookup", 8)
                .containsEntry("enum", 7).containsEntry("column", 7)
                .containsEntry("ref", 5);
        assertThat(missed).as("未召回的表题").isEmpty();
        System.out.println("EVAL_TABLE_RECALL=" + (60 - missed.size()) + "/60 missed="
                + missed);
    }

    @Test
    void twentyNormalQuestionsHaveZeroToolFalsePositive() {
        List<String> triggered = new ArrayList<>();
        for (JsonNode item : dataset.path("normal_questions")) {
            String question = item.path("question").asString();
            GateDecision decision = gate.evaluate(question, new ToolContext(1L, 7L, "eval"));
            if (decision != null && decision.isTool()) {
                triggered.add(item.path("id").asString() + ":" + question);
            }
        }
        assertThat(dataset.path("normal_questions").size()).isEqualTo(34);
        assertThat(triggered).as("普通题误触发").isEmpty();
        System.out.println("EVAL_NORMAL_FALSE_POSITIVE=" + triggered.size() + "/34");
    }

    @Test
    void strongRulesDisabledArmOnlyUsesProbeAndShowsContribution() {
        int tool = 0;
        for (JsonNode item : dataset.path("table_questions")) {
            GateDecision decision = gate.evaluate(item.path("question").asString(),
                    new ToolContext(1L, 7L, "eval"), false);
            if (decision != null && decision.isTool()) {
                tool++;
            }
        }
        System.out.println("EVAL_PROBE_ONLY_RECALL=" + tool + "/60");
        // 强规则（表名/列/引用/精确号/题号）贡献可见：禁用后必有漏召回
        assertThat(tool).isLessThan(60);
        assertThat(tool).isGreaterThan(0);
    }

    private static Path datasetPath() {
        for (Path candidate : List.of(Path.of("..", "docs", "eval", "tool-set-v1.json"),
                Path.of("docs", "eval", "tool-set-v1.json"))) {
            if (Files.exists(candidate)) {
                return candidate;
            }
        }
        throw new IllegalStateException("tool-set-v1.json not found");
    }

    private static void seedFixtures() {
        jdbc.update("INSERT INTO knowledge_base (id, name, created_by) VALUES (1, 'kb', 7),"
                + " (2, 'kb2', 7)");
        for (long docId : List.of(1L, 2L)) {
            jdbc.update("""
                    INSERT INTO document (id, kb_id, filename, ext, size_bytes, stored_path,
                      status, split_strategy, split_target_length, split_overlap,
                      split_heading_level, uploaded_by)
                    VALUES (?, ?, 'fixture.md', 'md', 1, 'p', 'SUCCESS',
                      'RECURSIVE_SEPARATOR', 500, 50, 2, 7)""",
                    docId, docId);
        }
        table(2001, 1, 1, "一年级三班花名册", "EXTRACTED");
        column(2001, 0, "班级", "TEXT", "DIM", false);
        column(2001, 1, "姓名", "TEXT", "TEXT", false);
        column(2001, 2, "学号", "TEXT", "ID", false);
        column(2001, 3, "金额", "MONEY", "MEASURE", false);
        column(2001, 4, "日期", "DATE", "TIME", false);

        table(2002, 1, 1, "采购合同台账", "EXTRACTED");
        column(2002, 0, "合同编号", "TEXT", "ID", false);
        column(2002, 1, "供应商", "TEXT", "DIM", false);
        column(2002, 2, "金额", "MONEY", "MEASURE", false);
        column(2002, 3, "签订日期", "DATE", "TIME", false);

        table(2003, 1, 1, "会议备注表", "PARTIAL");
        column(2003, 0, "备注", "TEXT", "TEXT", true);

        table(2004, 1, 1, "空白统计表", "EXTRACTED");
        column(2004, 0, "班级", "TEXT", "DIM", false);

        table(2005, 2, 2, "跨库花名册", "EXTRACTED");
        column(2005, 0, "班级", "TEXT", "DIM", false);

        table(2006, 1, 1, "类型演示表", "EXTRACTED");
        column(2006, 0, "数量", "NUMBER", "MEASURE", false);
        column(2006, 1, "单价", "MONEY", "MEASURE", false);
        column(2006, 2, "日期", "DATE", "TIME", false);
        column(2006, 3, "是否", "BOOL", "DIM", false);
        column(2006, 4, "名称", "TEXT", "DIM", false);

        table(2007, 1, 1, "一年级长名单", "EXTRACTED");
        column(2007, 0, "姓名", "TEXT", "TEXT", false);
        column(2007, 1, "学号", "TEXT", "ID", false);
    }

    private static void table(long id, long kbId, long docId, String caption, String status) {
        jdbc.update("""
                INSERT INTO document_table (id, kb_id, doc_id, table_index, caption,
                  source_type, header_row_count, column_count, data_row_count, cell_count,
                  status, extractor_version, schema_version)
                VALUES (?, ?, ?, ?, ?, 'MD', 1, 5, 0, 0, ?, 't', 1)""",
                id, kbId, docId, (int) (id % 100), caption, status);
    }

    private static void column(long tableId, int index, String header, String type,
                               String group, boolean review) {
        jdbc.update("""
                INSERT INTO document_table_column (id, table_id, col_index, header_text,
                  normalized_name, inferred_type, semantic_group, needs_review,
                  dictionary_source)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'SEED')""",
                tableId * 100L + index, tableId, index, header, header, type, group,
                review ? 1 : 0);
    }
}