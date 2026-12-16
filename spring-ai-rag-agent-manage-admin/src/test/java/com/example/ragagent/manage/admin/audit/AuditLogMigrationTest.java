package com.example.ragagent.manage.admin.audit;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfo;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

/**
 * 迁移一致性（T4 审查项：V6 audit_log 与并发工作流的 V5 不得冲突、validate 通过）。
 */
@SpringBootTest
@ActiveProfiles("test")
class AuditLogMigrationTest {

    @Autowired
    private Flyway flyway;

    @Autowired
    private JdbcTemplate jdbc;

    @Test
    void flywayValidatePassesAndVersionsAreUnique() {
        flyway.validate();
        MigrationInfo[] all = flyway.info().all();
        long v6 = 0;
        for (MigrationInfo m : all) {
            if (m.getVersion() != null && "6".equals(m.getVersion().getVersion())) {
                v6++;
                assertThat(m.getState().isApplied()).as("V6 应已应用").isTrue();
                assertThat(m.getDescription()).isEqualTo("audit log");
            }
        }
        assertThat(v6).as("V6 版本号唯一").isEqualTo(1);
        assertThat(flyway.info().pending()).as("不应有未应用迁移").isEmpty();
    }

    @Test
    void auditLogSchemaHasRequiredColumnsAndIndexes() {
        List<String> cols = jdbc.queryForList(
                "SELECT COLUMN_NAME FROM information_schema.COLUMNS "
                        + "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'audit_log'", String.class);
        assertThat(cols).contains(
                "id", "event_type", "actor_id", "actor_username", "actor_role", "target_type",
                "target_ids", "result", "deleted_count", "failed_count", "fail_detail",
                "ip", "cost_ms", "created_at");

        List<String> idx = jdbc.queryForList(
                "SELECT DISTINCT INDEX_NAME FROM information_schema.STATISTICS "
                        + "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'audit_log'", String.class);
        assertThat(idx).contains("idx_audit_actor_time", "idx_audit_event_time");
    }

    @Test
    void deletingKnowledgeBaseDoesNotCascadeAuditRows() {
        // 审计是操作快照：删库后历史审计必须保留（target_ids 是文本，不是外键）
        String sql = "SELECT COUNT(*) FROM information_schema.KEY_COLUMN_USAGE "
                + "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'audit_log' "
                + "AND REFERENCED_TABLE_NAME IS NOT NULL";
        Integer fk = jdbc.queryForObject(sql, Integer.class);
        assertThat(fk).as("audit_log 不应有外键（历史审计独立留存）").isZero();
    }
}
