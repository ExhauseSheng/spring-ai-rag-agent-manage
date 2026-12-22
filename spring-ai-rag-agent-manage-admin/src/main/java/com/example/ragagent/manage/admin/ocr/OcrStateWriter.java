package com.example.ragagent.manage.admin.ocr;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * OCR 状态落库（P1.2-S39 批次一最小实现；批次二由 OcrTaskService 扩展进度/部分成功）。
 *
 * <p>用显式单条 UPDATE 而非整行实体更新：只动 OCR 列与 document.status，
 * 不覆盖并发写入的解析列（与 qa_trace 的教训同源）。document 与 ocr 终态同一条语句落库，
 * 杜绝「status=SUCCESS 而 ocr_status 还在 RUNNING」的矛盾态被外部看到。</p>
 */
@Component
public class OcrStateWriter {

    private static final Logger log = LoggerFactory.getLogger(OcrStateWriter.class);

    private static final int MAX_REASON = 500;

    private final JdbcTemplate jdbc;

    public OcrStateWriter(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 进程/设备失败：document 与 ocr 同时落 FAILED。 */
    public void markFailed(Long docId, String reason) {
        jdbc.update("UPDATE document SET status='FAILED', ocr_status='FAILED', "
                + "ocr_fail_reason=? WHERE id=?", truncate(reason), docId);
    }

    /**
     * 进入排队：清进度、记录引擎版本。
     *
     * <p>守卫 {@code status='PARSING'}：禁止写出 {@code SUCCESS + PENDING} 这类矛盾态；
     * 影响 0 行（文档已被并发改终态/删除）时 WARN 并返回 false，由调用方决定放弃任务。</p>
     *
     * @return true=已进入 PENDING；false=状态已变化，未更新
     */
    public boolean markPending(Long docId, int totalPages, String engine) {
        int rows = jdbc.update("UPDATE document SET ocr_status='PENDING', ocr_pages_total=?, "
                        + "ocr_pages_done=0, ocr_engine=?, ocr_fail_reason=NULL "
                        + "WHERE id=? AND status='PARSING'",
                totalPages, engine, docId);
        if (rows == 0) {
            log.warn("OCR 入队被状态守卫拒绝（文档非 PARSING/不存在？）docId={}", docId);
            return false;
        }
        return true;
    }

    private static String truncate(String s) {
        if (s == null) {
            return null;
        }
        return s.length() <= MAX_REASON ? s : s.substring(0, MAX_REASON);
    }
}