package com.example.ragagent.manage.admin.ocr;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.transaction.support.TransactionTemplate;

import com.example.ragagent.manage.admin.document.DocumentMapper;
import com.example.ragagent.manage.admin.document.entity.KbDocument;
import com.example.ragagent.manage.admin.document.parse.ParseTaskService;
import com.example.ragagent.manage.admin.storage.StorageService;
import com.example.ragagent.manage.admin.testutil.Await;

/**
 * A4 真库证据（**不启动 Spring 上下文**：本机 Milvus 未起，22 个 {@code @SpringBootTest} 全是假红）。
 *
 * <p>手工 {@link DriverManagerDataSource} + {@link DataSourceTransactionManager} +
 * {@link TransactionTemplate}，在**隔离库** {@value #DB} 上建最小表：
 * <ul>
 *   <li><b>负控</b>：只调 {@code markPendingForce} 再删页（旧的「逐条自动提交」两步写法）——
 *       读者必须能观测到 {@code ocr_status=PENDING 且页表仍有 2 行} 的撕裂态，
 *       否则说明探针/隔离级别无效，正控的「通过」就是空的。</li>
 *   <li><b>正控</b>：{@code enqueue} 走真实事务——读者全程只能看到前后两态，且两态都出现过。</li>
 *   <li><b>提交后可见</b>：{@code enqueue} 返回后用**新连接**读到的就是新态。</li>
 * </ul>
 * 每次采样在**一条事务内**完成两次查询（MySQL REPEATABLE READ 快照），否则读到的是两个时刻。</p>
 */
class OcrEnqueueMidStateVisibleTest {

    private static final String DB = "a34s1rev_1226";
    private static final String OPTIONS =
            "?useUnicode=true&characterEncoding=utf8&serverTimezone=Asia/Shanghai"
                    + "&allowPublicKeyRetrieval=true&useSSL=false";
    private static final String SERVER_URL = "jdbc:mysql://127.0.0.1:3306/" + OPTIONS;
    private static final String URL = "jdbc:mysql://127.0.0.1:3306/" + DB + OPTIONS;
    private static final String USER = "root";
    private static final String PASSWORD = "root";

    private static final long DOC_ID = 9_810_001L;
    private static final String ENGINE = OcrEngineVersion.CURRENT;

    private static DriverManagerDataSource dataSource;
    private static JdbcTemplate jdbc;

    private DocumentOcrPageMapper pageMapper;
    private OcrStateWriter stateWriter;
    private OcrTaskService service;

    @BeforeAll
    static void createIsolatedSchema() throws Exception {
        try (Connection conn = DriverManager.getConnection(SERVER_URL, USER, PASSWORD);
             Statement st = conn.createStatement()) {
            st.execute("CREATE DATABASE IF NOT EXISTS `" + DB + "` "
                    + "DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci");
        }
        try (Connection conn = DriverManager.getConnection(URL, USER, PASSWORD);
             Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE IF NOT EXISTS document ("
                    + "id BIGINT NOT NULL PRIMARY KEY,"
                    + "status VARCHAR(20) NOT NULL,"
                    + "ocr_status VARCHAR(20) NULL,"
                    + "ocr_pages_total INT NULL,"
                    + "ocr_pages_done INT NULL,"
                    + "ocr_engine VARCHAR(64) NULL,"
                    + "ocr_fail_reason VARCHAR(500) NULL,"
                    + "updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP "
                    + "ON UPDATE CURRENT_TIMESTAMP"
                    + ") ENGINE=InnoDB");
            st.execute("CREATE TABLE IF NOT EXISTS document_ocr_page ("
                    + "id BIGINT NOT NULL PRIMARY KEY,"
                    + "doc_id BIGINT NOT NULL,"
                    + "page_no INT NOT NULL,"
                    + "`text` MEDIUMTEXT NULL,"
                    + "markdown TEXT NULL,"
                    + "is_table TINYINT NOT NULL DEFAULT 0,"
                    + "content_hash VARCHAR(64) NOT NULL,"
                    + "UNIQUE KEY uk_doc_page (doc_id, page_no)"
                    + ") ENGINE=InnoDB");
        }
        dataSource = new DriverManagerDataSource(URL, USER, PASSWORD);
        jdbc = new JdbcTemplate(dataSource);
    }

    @AfterAll
    static void dropIsolatedSchema() throws Exception {
        try (Connection conn = DriverManager.getConnection(SERVER_URL, USER, PASSWORD);
             Statement st = conn.createStatement()) {
            st.execute("DROP DATABASE IF EXISTS `" + DB + "`");
        }
        // 断言真的删干净了（不是“发了 DROP”就算）：DROP 失败会在这里红
        try (Connection conn = DriverManager.getConnection(SERVER_URL, USER, PASSWORD);
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT COUNT(*) FROM information_schema.SCHEMATA WHERE SCHEMA_NAME=?")) {
            ps.setString(1, DB);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                assertThat(rs.getInt(1)).as("隔离库必须被删掉").isZero();
            }
        }
    }

    @BeforeEach
    void setUp() {
        jdbc.update("DELETE FROM document_ocr_page WHERE doc_id=?", DOC_ID);
        jdbc.update("DELETE FROM document WHERE id=?", DOC_ID);

        pageMapper = mock(DocumentOcrPageMapper.class);
        // mapper 是 MyBatis 接口，这里用同一 DataSource 的 JdbcTemplate 桥接真实 SQL
        when(pageMapper.deleteByDoc(any())).thenAnswer(inv ->
                jdbc.update("DELETE FROM document_ocr_page WHERE doc_id=?", inv.<Long>getArgument(0)));
        DocumentMapper documentMapper = mock(DocumentMapper.class);
        when(documentMapper.selectById(any())).thenAnswer(inv -> selectDocument(inv.<Long>getArgument(0)));
        ThreadPoolTaskExecutor executor = mock(ThreadPoolTaskExecutor.class);
        doAnswer(inv -> null).when(executor).execute(any(Runnable.class));

        stateWriter = new OcrStateWriter(jdbc);
        TransactionTemplate txTemplate =
                new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        service = new OcrTaskService(
                documentMapper, pageMapper, mock(StorageService.class), stateWriter,
                mock(OcrDecisionService.class), mock(OcrPageRenderer.class),
                mock(OcrEngine.class), mock(OcrMarkdownMerger.class),
                mock(ParseTaskService.class), new OcrProperties(), executor, txTemplate);
    }

    private static KbDocument selectDocument(Long docId) {
        List<KbDocument> rows = jdbc.query("SELECT id, status, ocr_status, ocr_engine "
                        + "FROM document WHERE id=?",
                (rs, i) -> {
                    KbDocument doc = new KbDocument();
                    doc.setId(rs.getLong("id"));
                    doc.setStatus(rs.getString("status"));
                    doc.setOcrStatus(rs.getString("ocr_status"));
                    doc.setOcrEngine(rs.getString("ocr_engine"));
                    return doc;
                }, docId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private void seedFullSuccess() {
        jdbc.update("INSERT INTO document (id, status, ocr_status, ocr_pages_total, ocr_pages_done, "
                + "ocr_engine) VALUES (?, 'SUCCESS', 'SUCCESS', 2, 2, ?)", DOC_ID, ENGINE);
        for (int page = 1; page <= 2; page++) {
            jdbc.update("INSERT INTO document_ocr_page (id, doc_id, page_no, `text`, markdown, "
                    + "content_hash) VALUES (?, ?, ?, 'cached', 'cached', ?)",
                    DOC_ID * 100 + page, DOC_ID, page, "hash-" + page);
        }
    }

    /** 一条事务内读完两处（MySQL REPEATABLE READ 快照），否则读到的是两个时刻的拼接。 */
    private static String sampleOnce() throws SQLException {
        String snapshot;
        try (Connection conn = DriverManager.getConnection(URL, USER, PASSWORD)) {
            conn.setAutoCommit(false);
            String status;
            String ocrStatus;
            String total;
            String done;
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT status, ocr_status, ocr_pages_total, ocr_pages_done "
                            + "FROM document WHERE id=?")) {
                ps.setLong(1, DOC_ID);
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    status = rs.getString(1);
                    ocrStatus = rs.getString(2);
                    total = rs.getString(3);
                    done = rs.getString(4);
                }
            }
            String rows;
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT COUNT(*) FROM document_ocr_page WHERE doc_id=?")) {
                ps.setLong(1, DOC_ID);
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    rows = rs.getString(1);
                }
            }
            conn.commit();
            snapshot = status + "/" + ocrStatus + "/" + total + "/" + done + "/rows=" + rows;
        }
        return snapshot;
    }

    private static String readOnNewConnection() throws SQLException {
        return sampleOnce();
    }

    @Test
    @Timeout(30)
    void negativeControlProvesTheTwoStepWindowIsObservable() throws Exception {
        seedFullSuccess();
        AtomicBoolean tornObserved = new AtomicBoolean();
        AtomicBoolean stop = new AtomicBoolean();
        List<String> samples = new CopyOnWriteArrayList<>();
        Thread reader = new Thread(() -> {
            while (!stop.get()) {
                try {
                    String snapshot = sampleOnce();
                    samples.add(snapshot);
                    if (snapshot.startsWith("PARSING/PENDING/") && snapshot.endsWith("/rows=2")) {
                        tornObserved.set(true);
                    }
                } catch (SQLException e) {
                    samples.add("error:" + e.getMessage());
                }
            }
        });
        reader.setDaemon(true);
        reader.start();
        try {
            // 旧的「两步」写法：先只 markPendingForce（自动提交），再删页
            assertThat(stateWriter.markPendingForce(DOC_ID, ENGINE)).isTrue();
            Await.until("读者观测到 PENDING & 页表仍有 2 行的撕裂态",
                    Duration.ofSeconds(5), tornObserved::get);
            pageMapper.deleteByDoc(DOC_ID);
            assertThat(stateWriter.refreshDoneFromPages(DOC_ID)).isTrue();
            Await.until("读者观测到收敛态", Duration.ofSeconds(5),
                    () -> samples.contains("PARSING/PENDING/null/0/rows=0"));
        } finally {
            stop.set(true);
            reader.join(3000L);
        }
        assertThat(tornObserved).as("负控失败 ⇒ 探针/隔离级别无效，正控的绿不算证据").isTrue();
        assertThat(samples).contains("PARSING/PENDING/null/2/rows=2");
    }

    @Test
    @Timeout(30)
    void positiveControlOnlyShowsBeforeAndAfterStates() throws Exception {
        seedFullSuccess();
        AtomicBoolean stop = new AtomicBoolean();
        List<String> samples = new CopyOnWriteArrayList<>();
        Thread reader = new Thread(() -> {
            while (!stop.get()) {
                try {
                    samples.add(sampleOnce());
                } catch (SQLException e) {
                    samples.add("error:" + e.getMessage());
                }
            }
        });
        reader.setDaemon(true);
        reader.start();
        try {
            Await.until("读者先看到稳定的初始态", Duration.ofSeconds(5),
                    () -> samples.contains("SUCCESS/SUCCESS/2/2/rows=2"));
            assertThat(service.enqueue(DOC_ID, true)).isTrue();
            Await.until("读者看到提交后的新态", Duration.ofSeconds(5),
                    () -> samples.contains("PARSING/PENDING/null/0/rows=0"));
            Thread.sleep(50L);
        } finally {
            stop.set(true);
            reader.join(3000L);
        }

        assertThat(samples).as("全程只允许前后两态（含中间态即撕裂）").allMatch(s ->
                "SUCCESS/SUCCESS/2/2/rows=2".equals(s) || "PARSING/PENDING/null/0/rows=0".equals(s));
        assertThat(samples).as("两种允许态都必须出现（防假绿）")
                .contains("SUCCESS/SUCCESS/2/2/rows=2", "PARSING/PENDING/null/0/rows=0");
        assertThat(readOnNewConnection()).as("enqueue 返回即已提交")
                .isEqualTo("PARSING/PENDING/null/0/rows=0");
    }

    @Test
    @Timeout(30)
    void guardRejectionLeavesNothingDeletedOrChanged() throws Exception {
        jdbc.update("INSERT INTO document (id, status, ocr_status, ocr_pages_total, ocr_pages_done, "
                + "ocr_engine) VALUES (?, 'PARSING', 'RUNNING', 2, 2, ?)", DOC_ID, ENGINE);
        jdbc.update("INSERT INTO document_ocr_page (id, doc_id, page_no, `text`, markdown, "
                + "content_hash) VALUES (?, ?, 1, 'x', 'x', 'h')", DOC_ID * 100 + 1, DOC_ID);

        assertThat(service.enqueue(DOC_ID, true)).isFalse();

        assertThat(readOnNewConnection()).isEqualTo("PARSING/RUNNING/2/2/rows=1");
    }
}