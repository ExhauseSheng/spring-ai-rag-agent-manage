package com.example.ragagent.manage.admin.table;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.Map;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * P2-4：caption 精确路必须 SQL 侧过滤——目标表排在第 25 位也不能因 LIMIT 丢失。
 */
class TableCardRepositoryExactTest {

    private static final String DB = "table_b1_repo";
    private static final String SERVER = "jdbc:mysql://127.0.0.1:3306/"
            + "?useUnicode=true&characterEncoding=utf8&serverTimezone=Asia/Shanghai"
            + "&allowPublicKeyRetrieval=true&useSSL=false";
    private static final String URL = "jdbc:mysql://127.0.0.1:3306/" + DB
            + "?useUnicode=true&characterEncoding=utf8&serverTimezone=Asia/Shanghai"
            + "&allowPublicKeyRetrieval=true&useSSL=false";

    private static JdbcTemplate jdbc;
    private static TableCardRepository repository;
    private static long targetTableId;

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
        jdbc = new JdbcTemplate(ds);
        repository = new TableCardRepository(jdbc);
        jdbc.update("INSERT INTO knowledge_base (id, name, created_by) VALUES (1, 'kb', 7)");
        jdbc.update("""
                INSERT INTO document (id, kb_id, filename, ext, size_bytes, stored_path, status,
                  split_strategy, split_target_length, split_overlap, split_heading_level,
                  uploaded_by) VALUES (1, 1, 'a.docx', 'docx', 1, 'p', 'SUCCESS',
                  'RECURSIVE_SEPARATOR', 500, 50, 2, 7)""");
        for (int i = 1; i <= 30; i++) {
            long tableId = 1000 + i;
            String caption = i == 25 ? "一年级三班花名册" : "普通表" + i;
            jdbc.update(""" 
                    INSERT INTO document_table (id, kb_id, doc_id, table_index, caption,
                      source_type, header_row_count, column_count, data_row_count, cell_count,
                      status, extractor_version, schema_version)
                    VALUES (?, 1, 1, ?, ?, 'DOCX', 1, 1, 1, 1, 'PARTIAL', 't', 1)""",
                    tableId, i, caption);
            jdbc.update("""
                    INSERT INTO document_table_column (id, table_id, col_index, header_text,
                      normalized_name, inferred_type, semantic_group, dictionary_source)
                    VALUES (?, ?, 0, '班级', '班级', 'TEXT', 'DIM', 'SEED')""",
                    tableId * 10L, tableId);
            if (i == 25) {
                targetTableId = tableId;
            }
        }
    }

    @Test
    void targetBeyondFirstTwentyIsStillFound() {
        Map<Long, Double> scores = repository.exactCandidates(1L, "一年级三班", 5);

        assertThat(scores).containsKey(targetTableId);
        assertThat(scores.get(targetTableId)).isEqualTo(0.85);
    }
}