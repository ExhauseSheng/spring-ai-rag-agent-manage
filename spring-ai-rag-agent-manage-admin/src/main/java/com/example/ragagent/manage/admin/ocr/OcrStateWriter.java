package com.example.ragagent.manage.admin.ocr;

import java.time.LocalDateTime;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * OCR 状态落库（S39）：所有裸 SQL 显式 {@code updated_at=NOW()}。这是**防御性写法**：
 * 当前 DDL 带 {@code on update CURRENT_TIMESTAMP}，任何业务列更新都会自动刷新，
 * 因此在本 schema 下“删掉 NOW() 必须转红”的变异**物理不可观测**（S44 已实证）。
 * 保留显式写法是为了不依赖隐式行为；不要误以为有测试在守它。
 * 另：MyBatis-Plus 自动填充对裸 SQL 不生效，漏了会让长时间 RUNNING 的任务被自己的
 * 5 分钟停滞清扫杀掉。所有终态/迁移都带
 * {@code status='PARSING'} 守卫，禁止写出 SUCCESS+PENDING/RUNNING 矛盾态。
 */
@Component
public class OcrStateWriter {

    private static final Logger log = LoggerFactory.getLogger(OcrStateWriter.class);
    private static final int MAX_REASON = 500;

    private final JdbcTemplate jdbc;

    public OcrStateWriter(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 提交条件：未开始/失败/部分成功才允许入队；任务键=doc_id；页数未知置 NULL。 */
    public boolean markPending(Long docId, String engine) {
        int rows = jdbc.update("UPDATE document SET ocr_status='PENDING', ocr_pages_total=NULL, "
                        + "ocr_pages_done=0, ocr_engine=?, ocr_fail_reason=NULL, updated_at=NOW() "
                        + "WHERE id=? AND status='PARSING' "
                        + "AND (ocr_status IS NULL OR ocr_status IN ('FAILED','PARTIAL'))",
                engine, docId);
        if (rows == 0) {
            log.warn("OCR 入队被状态守卫拒绝（非 PARSING/已在队列？）docId={}", docId);
            return false;
        }
        return true;
    }

    /** 显式 force 重识别：不带 engine 过滤（同引擎手动重试必须真跑）。 */
    public boolean markPendingForce(Long docId, String engine) {
        int rows = jdbc.update("UPDATE document SET status='PARSING', ocr_status='PENDING', "
                        + "ocr_pages_total=NULL, ocr_pages_done=0, ocr_engine=?, "
                        + "ocr_fail_reason=NULL, updated_at=NOW() "
                        + "WHERE id=? AND status IN ('SUCCESS','FAILED')",
                engine, docId);
        if (rows == 0) {
            log.warn("OCR force 入队被状态守卫拒绝 docId={}", docId);
            return false;
        }
        return true;
    }

    /** 渲染完成，写入实际页数并进入 RUNNING。 */
    public boolean markRunning(Long docId, int totalPages) {
        int rows = jdbc.update("UPDATE document SET ocr_status='RUNNING', ocr_pages_total=?, "
                        + "ocr_pages_done=0, ocr_fail_reason=NULL, updated_at=NOW() "
                        + "WHERE id=? AND status='PARSING' AND ocr_status='PENDING'",
                totalPages, docId);
        return rows > 0;
    }

    /** 页进度：必须显式更新 updated_at，否则被 5 分钟 RUNNING 清扫误杀。 */
    public boolean progress(Long docId, int done) {
        int rows = jdbc.update("UPDATE document SET ocr_pages_done=?, updated_at=NOW() "
                        + "WHERE id=? AND status='PARSING' AND ocr_status='RUNNING'",
                done, docId);
        return rows > 0;
    }

    /** OCR 成功/部分成功、但切分/向量化失败：document FAILED，ocr 落 SUCCESS/PARTIAL（矩阵允许）。 */
    public void markIndexFailed(Long docId, String reason, String ocrStatus) {
        jdbc.update("UPDATE document SET status='FAILED', ocr_status=?, fail_reason=?, updated_at=NOW() "
                        + "WHERE id=? AND status='PARSING'",
                ocrStatus, truncate(reason), docId);
    }

    /** OCR 0 页成功 / 等显卡超时 / 重复抢占：document+ocr 同时 FAILED。 */
    public void markFailed(Long docId, String reason) {
        jdbc.update("UPDATE document SET status='FAILED', ocr_status='FAILED', "
                        + "ocr_fail_reason=?, fail_reason=?, updated_at=NOW() "
                        + "WHERE id=? AND status='PARSING' AND ocr_status IN ('PENDING','RUNNING')",
                truncate(reason), truncate(reason), docId);
    }

    /** 让路/等待（未拿到租约）：回 PENDING 并清进度，重投守卫可接受；v1 无页缓存。 */
    public boolean markWaitingPending(Long docId) {
        int rows = jdbc.update("UPDATE document SET ocr_status='PENDING', ocr_pages_total=NULL, "
                        + "ocr_pages_done=0, ocr_fail_reason=NULL, updated_at=NOW() "
                        + "WHERE id=? AND status='PARSING' AND ocr_status IN ('PENDING','RUNNING')",
                docId);
        return rows > 0;
    }

    /** 启动接管结果：RUNNING 抢救数 + 新近 PENDING 重投数（分开计数/日志）。 */
    public record Takeover(java.util.List<Long> running, java.util.List<Long> pending) {
        public java.util.List<Long> all() {
            java.util.List<Long> all = new java.util.ArrayList<>(running);
            all.addAll(pending);
            return all;
        }
    }

    /**
     * 启动重启接管（A4/P1-4）：RUNNING 任意陈旧度 → PENDING；新近 PENDING（排队/被抢占）
     * 一起重投。超过 pending-timeout 的旧 PENDING 不捞，留给 30min 排队清扫判定。
     */
    public Takeover takeoverOnStartup(long pendingTimeoutMs) {
        java.util.List<Long> running = jdbc.queryForList(
                "SELECT id FROM document WHERE status='PARSING' AND ocr_status='RUNNING'", Long.class);
        java.time.LocalDateTime pendingSince = java.time.LocalDateTime.now()
                .minusNanos(Math.max(0L, pendingTimeoutMs) * 1_000_000L);
        java.util.List<Long> recentPending = jdbc.queryForList(
                "SELECT id FROM document WHERE status='PARSING' AND ocr_status='PENDING' "
                        + "AND updated_at >= ?", Long.class, pendingSince);
        if (!running.isEmpty()) {
            jdbc.update("UPDATE document SET ocr_status='PENDING', ocr_pages_total=NULL, "
                    + "ocr_pages_done=0, updated_at=NOW() "
                    + "WHERE status='PARSING' AND ocr_status='RUNNING'");
        }
        return new Takeover(running, recentPending);
    }

    /** 在线抢占：回 PENDING（页数/进度清零，v1 无页缓存），updated_at 重置。 */
    public boolean markPreemptedPending(Long docId) {
        int rows = jdbc.update("UPDATE document SET ocr_status='PENDING', ocr_pages_total=NULL, "
                        + "ocr_pages_done=0, ocr_fail_reason='OCR 抢占后等待重试', updated_at=NOW() "
                        + "WHERE id=? AND status='PARSING' AND ocr_status='RUNNING'",
                docId);
        return rows > 0;
    }

    /** 同一文档在线抢占 ≥5 次：FAILED，文案区分“在线繁忙”而非显存超时。 */
    public void markPreemptFailed(Long docId, String reason) {
        jdbc.update("UPDATE document SET status='FAILED', ocr_status='FAILED', "
                        + "ocr_fail_reason=?, fail_reason=?, updated_at=NOW() "
                        + "WHERE id=? AND status='PARSING' AND ocr_status IN ('RUNNING','PENDING')",
                truncate(reason), truncate(reason), docId);
    }

    /** 60s 清扫（启动先跑一次）：PENDING 30min（排队/崩溃），RUNNING 5min（执行停滞）。 */
    public int sweepStale() {
        // 三类分开：真显存超时由 worker 立即写；这里区分“抢占后未恢复”/排队/执行停滞
        int preempted = jdbc.update("UPDATE document SET status='FAILED', ocr_status='FAILED', "
                        + "ocr_fail_reason='OCR 抢占后未恢复（5 分钟未重新调度）', "
                        + "fail_reason='OCR 抢占后未恢复（5 分钟未重新调度）', updated_at=NOW() "
                        + "WHERE status='PARSING' AND ocr_status='PENDING' "
                        + "AND ocr_fail_reason='OCR 抢占后等待重试' AND updated_at < ?",
                LocalDateTime.now().minusMinutes(5));
        int queued = jdbc.update("UPDATE document SET status='FAILED', ocr_status='FAILED', "
                        + "ocr_fail_reason='OCR 排队超时（30 分钟未开始）', fail_reason='OCR 排队超时（30 分钟未开始）', "
                        + "updated_at=NOW() WHERE status='PARSING' AND ocr_status='PENDING' "
                        + "AND (ocr_fail_reason IS NULL OR ocr_fail_reason <> 'OCR 抢占后等待重试') "
                        + "AND updated_at < ?",
                LocalDateTime.now().minusMinutes(30));
        int running = jdbc.update("UPDATE document SET status='FAILED', ocr_status='FAILED', "
                        + "ocr_fail_reason='OCR 执行停滞（5 分钟未推进）', fail_reason='OCR 执行停滞（5 分钟未推进）', "
                        + "updated_at=NOW() WHERE status='PARSING' AND ocr_status='RUNNING' "
                        + "AND updated_at < ?",
                LocalDateTime.now().minusMinutes(5));
        return preempted + queued + running;
    }

    private static String truncate(String s) {
        if (s == null) {
            return null;
        }
        return s.length() <= MAX_REASON ? s : s.substring(0, MAX_REASON);
    }
}