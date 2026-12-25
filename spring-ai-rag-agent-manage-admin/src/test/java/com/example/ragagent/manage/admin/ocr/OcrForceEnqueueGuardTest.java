package com.example.ragagent.manage.admin.ocr;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

/**
 * P1 回归：`ocrMode=force` 上传**新文档**时必须能入队。
 *
 * <p>上传链路先落 status=PARSING 且 ocr_status=NULL，再 enqueue(force=true)。旧守卫只认
 * status IN ('SUCCESS','FAILED')，新行永远 0 行 → 500「OCR 任务入队失败」。本用例直接打
 * 真实 DB 守卫：PARSING+NULL 必须 True；PARSING+RUNNING（已在跑）必须 False（防二次入队）。</p>
 *
 * <p>变异验证：把 markPendingForce 守卫改回 `status IN ('SUCCESS','FAILED')`，本用例第一条断言必红。</p>
 */
@SpringBootTest
@ActiveProfiles("test")
class OcrForceEnqueueGuardTest {

    private static final long NEW_DOC_ID = 990_000_001L;
    private static final long RUNNING_DOC_ID = 990_000_002L;

    @Autowired
    private OcrStateWriter writer;

    @Autowired
    private JdbcTemplate jdbc;

    @BeforeEach
    @AfterEach
    void cleanup() {
        jdbc.update("DELETE FROM document WHERE id IN (?, ?)", NEW_DOC_ID, RUNNING_DOC_ID);
    }

    private void insertDocument(long id, String ocrStatus) {
        jdbc.update("INSERT INTO document (id, kb_id, filename, ext, size_bytes, stored_path, status, "
                        + "split_strategy, split_target_length, split_overlap, split_heading_level, "
                        + "uploaded_by, ocr_status) "
                        + "VALUES (?, 1, 'force-guard.pdf', 'pdf', 1, '/test/force-guard.pdf', 'PARSING', "
                        + "'RECURSIVE_SEPARATOR', 500, 50, 2, 1, ?)",
                id, ocrStatus);
    }

    @Test
    void forceEnqueueAcceptsNewParsingRowButNotInFlight() {
        insertDocument(NEW_DOC_ID, null);

        assertThat(writer.markPendingForce(NEW_DOC_ID, OcrEngineVersion.CURRENT))
                .as("新上传行 PARSING + ocr_status=NULL 必须允许 force 入队（否则上传 500）")
                .isTrue();
        assertThat(jdbc.queryForObject(
                "SELECT ocr_status FROM document WHERE id=?", String.class, NEW_DOC_ID))
                .as("入队后应进入 PENDING")
                .isEqualTo("PENDING");

        insertDocument(RUNNING_DOC_ID, "RUNNING");

        assertThat(writer.markPendingForce(RUNNING_DOC_ID, OcrEngineVersion.CURRENT))
                .as("已在跑的 PARSING 行不得被 force 二次入队")
                .isFalse();
        assertThat(jdbc.queryForObject(
                "SELECT ocr_status FROM document WHERE id=?", String.class, RUNNING_DOC_ID))
                .as("在跑状态必须保持 RUNNING 不被覆盖")
                .isEqualTo("RUNNING");
    }
}