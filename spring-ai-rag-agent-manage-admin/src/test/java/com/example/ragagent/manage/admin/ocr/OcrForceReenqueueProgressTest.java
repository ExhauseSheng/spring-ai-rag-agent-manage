package com.example.ragagent.manage.admin.ocr;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.support.TransactionTemplate;

import com.example.ragagent.manage.admin.document.DocumentMapper;
import com.example.ragagent.manage.admin.document.parse.ParseTaskService;
import com.example.ragagent.manage.admin.storage.StorageService;

/**
 * P3：force 重识别清页后，`ocr_pages_done` 必须与页表行数一致。
 *
 * <p>缺陷：`markPendingForce` 先按旧页数派生 done，`OcrTaskService` 之后才删页 →
 * PENDING 窗口内 done=旧页数 / 页表 0 行。修法：删页后立即用 DONE_FROM_PAGES 重派生；
 * 且守卫拒绝时不得删页。</p>
 */
@SpringBootTest
@ActiveProfiles("test")
class OcrForceReenqueueProgressTest {

    private static final long DOC_CLEAR = 9_900_001_001L;
    private static final long DOC_NO_CLEAR = 9_900_001_002L;
    private static final long DOC_REJECTED = 9_900_001_003L;
    private static final long DOC_ENGINE = 9_900_001_004L;
    private static final long PAGE_ID_BASE = 9_900_002_000L;

    @Autowired
    private DocumentMapper documentMapper;
    @Autowired
    private DocumentOcrPageMapper pageMapper;
    @Autowired
    private OcrStateWriter stateWriter;
    @Autowired
    private JdbcTemplate jdbc;
    /** A4：enqueue 已事务化，这里直接复用 Boot 自动配置的 TransactionTemplate。 */
    @Autowired
    private TransactionTemplate txTemplate;

    private OcrTaskService service;

    @BeforeEach
    @AfterEach
    void cleanup() {
        jdbc.update("DELETE FROM document_ocr_page WHERE doc_id IN (?, ?, ?, ?)",
                DOC_CLEAR, DOC_NO_CLEAR, DOC_REJECTED, DOC_ENGINE);
        jdbc.update("DELETE FROM document WHERE id IN (?, ?, ?, ?)",
                DOC_CLEAR, DOC_NO_CLEAR, DOC_REJECTED, DOC_ENGINE);
    }

    @BeforeEach
    void setUp() {
        ThreadPoolTaskExecutor executor = mock(ThreadPoolTaskExecutor.class);
        service = new OcrTaskService(
                documentMapper, pageMapper, mock(StorageService.class), stateWriter,
                mock(OcrDecisionService.class), mock(OcrPageRenderer.class),
                mock(OcrEngine.class), mock(OcrMarkdownMerger.class),
                mock(ParseTaskService.class),
                new OcrProperties(), executor, txTemplate);
    }

    private void insertDocument(long id, String status, String ocrStatus, int done) {
        jdbc.update("INSERT INTO document (id, kb_id, filename, ext, size_bytes, stored_path, status, "
                        + "split_strategy, split_target_length, split_overlap, split_heading_level, "
                        + "uploaded_by, ocr_status, ocr_pages_done) "
                        + "VALUES (?, 1, 'p3.pdf', 'pdf', 1, '/p3.pdf', ?, "
                        + "'RECURSIVE_SEPARATOR', 500, 50, 2, 1, ?, ?)",
                id, status, ocrStatus, done);
    }

    private void insertPages(long docId, int count) {
        for (int page = 1; page <= count; page++) {
            jdbc.update("INSERT INTO document_ocr_page "
                            + "(id, doc_id, page_no, `text`, markdown, is_table, content_hash) "
                            + "VALUES (?, ?, ?, ?, ?, 0, ?)",
                    PAGE_ID_BASE + docId % 1000 + page, docId, page,
                    "t" + page, "m" + page, "a".repeat(64));
        }
    }

    private int doneOf(long docId) {
        return jdbc.queryForObject(
                "SELECT ocr_pages_done FROM document WHERE id=?", Integer.class, docId);
    }

    @Test
    void clearPageCaseRefreshesDoneToZero() {
        insertDocument(DOC_CLEAR, "SUCCESS", "SUCCESS", 2);
        insertPages(DOC_CLEAR, 2);

        assertThat(service.enqueue(DOC_CLEAR, true)).isTrue();

        assertThat(pageMapper.countByDoc(DOC_CLEAR)).isZero();
        assertThat(doneOf(DOC_CLEAR))
                .as("删页后 done 必须重派生为真实行数 0")
                .isZero();
        assertThat(jdbc.queryForObject("SELECT ocr_status FROM document WHERE id=?",
                String.class, DOC_CLEAR)).isEqualTo("PENDING");
    }

    @Test
    void noClearCaseKeepsDoneAndPages() {
        insertDocument(DOC_NO_CLEAR, "SUCCESS", "PARTIAL", 2);
        insertPages(DOC_NO_CLEAR, 2);

        assertThat(service.enqueue(DOC_NO_CLEAR, true)).isTrue();

        assertThat(pageMapper.countByDoc(DOC_NO_CLEAR)).isEqualTo(2);
        assertThat(doneOf(DOC_NO_CLEAR)).isEqualTo(2);
    }

    @Test
    void guardRejectedCaseDoesNotDeletePagesOrChangeDone() {
        insertDocument(DOC_REJECTED, "PARSING", "RUNNING", 2);
        insertPages(DOC_REJECTED, 2);

        assertThat(service.enqueue(DOC_REJECTED, true)).isFalse();

        assertThat(pageMapper.countByDoc(DOC_REJECTED)).isEqualTo(2);
        assertThat(doneOf(DOC_REJECTED)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT ocr_status FROM document WHERE id=?",
                String.class, DOC_REJECTED)).isEqualTo("RUNNING");
    }

    @Test
    void engineChangeClearsCachedPagesEvenOnPartial() {
        // fake→vision：页缓存来自另一引擎，必须清掉，避免 fake 产出被真实视觉复用
        insertDocument(DOC_ENGINE, "PARSING", "PARTIAL", 2);
        insertPages(DOC_ENGINE, 2);
        jdbc.update("UPDATE document SET ocr_engine='fake-v1' WHERE id=?", DOC_ENGINE);

        assertThat(service.enqueue(DOC_ENGINE, false)).isTrue();

        assertThat(pageMapper.countByDoc(DOC_ENGINE)).isZero();
        assertThat(doneOf(DOC_ENGINE)).isZero();
        assertThat(jdbc.queryForObject("SELECT ocr_engine FROM document WHERE id=?",
                String.class, DOC_ENGINE)).isEqualTo("vision-openai-ocr-v1");
    }
}