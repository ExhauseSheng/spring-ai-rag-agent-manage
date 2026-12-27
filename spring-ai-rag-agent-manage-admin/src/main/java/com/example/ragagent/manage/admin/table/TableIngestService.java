package com.example.ragagent.manage.admin.table;

import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import com.example.ragagent.manage.admin.common.LogSafe;
import com.example.ragagent.manage.admin.document.entity.KbDocument;

/**
 * 表格旁路接入：**在文档已经 SUCCESS 之后**异步提取 + 落库（§8.1 / 深审 P2-3）。
 *
 * <p>三条硬约束：
 * <ol>
 *   <li>开关关 → {@link #submit} 立即返回：不读文件、不写表、不改 document 列（默认等价）；</li>
 *   <li>旁路任务跑在独立 {@code tableExecutor}（不占 parse 线程）；队列满只记
 *       {@code PARTIAL + TABLE_QUEUE_FULL}，**文档绝不 FAILED**；</li>
 *   <li>落库成功后才调 A7 hook（默认 no-op），hook 自身异常同样不向上抛。</li>
 * </ol></p>
 *
 * <p>reparse 语义（§8.2 / 深审 P2-1）：提取失败时先探测**旧表是否可用**——
 * 有（EXTRACTED/READY）→ 保留旧表原 status，文档置 {@code PARTIAL + REPARSE_FAILED_KEPT_PREVIOUS}；
 * 无 → {@code FAILED}。</p>
 */
@Service
public class TableIngestService {

    private static final Logger log = LoggerFactory.getLogger(TableIngestService.class);

    /** 旧的可用表状态（§8.2 + P1-1：PARTIAL 也是「有可用列」的表）。 */
    private static final String USABLE_STATUS_SQL =
            "SELECT COUNT(*) FROM document_table WHERE doc_id = ?"
                    + " AND status IN ('EXTRACTED','READY','PARTIAL')";

    private final TableProperties props;
    private final TableExtractionService extractionService;
    private final TablePersistenceService persistenceService;
    private final TableIngestHook ingestHook;
    private final JdbcTemplate jdbc;
    private final Executor tableExecutor;

    public TableIngestService(TableProperties props, TableExtractionService extractionService,
                              TablePersistenceService persistenceService,
                              TableIngestHook ingestHook, JdbcTemplate jdbc,
                              @Qualifier("tableExecutor") Executor tableExecutor) {
        this.props = props;
        this.extractionService = extractionService;
        this.persistenceService = persistenceService;
        this.ingestHook = ingestHook;
        this.jdbc = jdbc;
        this.tableExecutor = tableExecutor;
    }

    /** 供接入层判断（也用于测试断言"关时完全没动作"）。 */
    public boolean isEnabled() {
        return props.isEnabled();
    }

    /**
     * 接入点：提交旁路任务（不阻塞调用方）。队列满只降级状态，不抛出、不影响文档状态。
     */
    public void submit(KbDocument doc) {
        if (!props.isEnabled() || doc == null || doc.getId() == null) {
            return;
        }
        try {
            tableExecutor.execute(() -> afterParseSuccess(doc));
        } catch (RejectedExecutionException e) {
            log.warn("event=table_ingest docId={} rejected=true reason=TABLE_QUEUE_FULL", doc.getId());
            markStatus(doc.getId(), "PARTIAL", "TABLE_QUEUE_FULL");
        }
    }

    /**
     * best-effort：失败只写 document.table_* 状态，绝不抛出。
     */
    public void afterParseSuccess(KbDocument doc) {
        if (!props.isEnabled() || doc == null || doc.getId() == null) {
            return;
        }
        try {
            TableExtractionResult extraction = extractionService.extract(doc.getKbId(),
                    doc.getId(), doc.getExt(), doc.getFilename(), doc.getStoredPath());
            if (extraction.status() == TableExtractionResult.Status.UNSUPPORTED) {
                markStatus(doc.getId(), "UNSUPPORTED", "UNSUPPORTED_FORMAT");
                return;
            }
            if (extraction.status() == TableExtractionResult.Status.NONE) {
                markStatus(doc.getId(), "NONE", null);
                return;
            }
            if (extraction.status() == TableExtractionResult.Status.FAILED) {
                boolean hasPrevious = hasUsableTables(doc.getId());
                String warn = hasPrevious ? "REPARSE_FAILED_KEPT_PREVIOUS"
                        : TableExtractionService.summarizeWarnings(extraction.warnings(), 500);
                markStatus(doc.getId(), hasPrevious ? "PARTIAL" : "FAILED", warn);
                return;
            }
            TablePersistenceService.TablePersistResult persisted =
                    persistenceService.replace(doc.getId(), extraction);
            if (persisted.tableIds() == null || persisted.tableIds().isEmpty()) {
                return;
            }
            try {
                ingestHook.afterTablesPersisted(doc.getId(), persisted.tableIds());
            } catch (Exception e) {
                log.warn("event=table_ingest docId={} phase=hook reason={}", doc.getId(),
                        LogSafe.reason(LogSafe.TABLE_PERSIST_FAILED, e));
            }
        } catch (Exception e) {
            log.warn("event=table_ingest docId={} phase=extract reason={}", doc.getId(),
                    LogSafe.reason(LogSafe.TABLE_EXTRACT_FAILED, e));
            markStatus(doc.getId(), hasUsableTables(doc.getId()) ? "PARTIAL" : "FAILED",
                    "EXTRACT_FAILED");
        }
    }

    /** 旧表是否仍可用（EXTRACTED/READY）；探测失败按「无旧表」处理（宁可报 FAILED 不报假 PARTIAL）。 */
    boolean hasUsableTables(Long docId) {
        try {
            Integer count = jdbc.queryForObject(USABLE_STATUS_SQL, Integer.class, docId);
            return count != null && count > 0;
        } catch (Exception e) {
            log.warn("event=table_ingest docId={} phase=probe reason={}", docId,
                    LogSafe.reason(LogSafe.TABLE_PERSIST_FAILED, e));
            return false;
        }
    }

    /** 只更新 document 的 table_*（短更新，不受表格事务影响）。 */
    private void markStatus(Long docId, String status, String warn) {
        try {
            if ("UNSUPPORTED".equals(status)) {
                jdbc.update("UPDATE document SET table_extract_status = ?, table_count = 0,"
                        + " table_extract_warn = ? WHERE id = ?", status, warn, docId);
            } else {
                jdbc.update("UPDATE document SET table_extract_status = ?, table_extract_warn = ?"
                        + " WHERE id = ?", status, warn, docId);
            }
        } catch (Exception e) {
            log.warn("event=table_ingest docId={} phase=mark reason={}", docId,
                    LogSafe.reason(LogSafe.TABLE_PERSIST_FAILED, e));
        }
    }

    /** 供测试/排查：列表去重（保留顺序）。 */
    static List<String> distinct(List<String> values) {
        return values == null ? List.of()
                : new java.util.ArrayList<>(new java.util.LinkedHashSet<>(values));
    }
}