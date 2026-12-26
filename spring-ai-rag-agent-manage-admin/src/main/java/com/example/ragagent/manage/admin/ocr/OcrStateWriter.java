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

    /**
     * 进度唯一来源（B3）：ocr_pages_done 一律由 V16 页表行数派生，不在内存/别处各记一遍。
     * **语义是“已完成页数（行数）”，不是“最高页号”**——有缺口时（如第 8 页失败、9–12 成功）
     * 两者不等，前端“识别中 x/y 页”必须按行数显示。
     * 相关子查询引用外层 document.id；子查询表不同，MySQL 允许。
     */
    private static final String DONE_FROM_PAGES =
            "(SELECT COUNT(*) FROM document_ocr_page p WHERE p.doc_id=document.id)";

    private final JdbcTemplate jdbc;

    public OcrStateWriter(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 提交条件：未开始/失败/部分成功才允许入队；任务键=doc_id；页数未知置 NULL。 */
    public boolean markPending(Long docId, String engine) {
        int rows = jdbc.update("UPDATE document SET ocr_status='PENDING', ocr_pages_total=NULL, "
                        + "ocr_pages_done=" + DONE_FROM_PAGES + ", ocr_engine=?, ocr_fail_reason=NULL, "
                        + "updated_at=NOW() "
                        + "WHERE id=? AND status='PARSING' "
                        + "AND (ocr_status IS NULL OR ocr_status IN ('FAILED','PARTIAL'))",
                engine, docId);
        if (rows == 0) {
            log.warn("OCR 入队被状态守卫拒绝（非 PARSING/已在队列？）docId={}", docId);
            return false;
        }
        return true;
    }

    /**
     * 显式 force 重识别：不带 engine 过滤（同引擎手动重试必须真跑）。
     *
     * <p>守卫必须同时覆盖「未入队的 PARSING 新行」（上传时先落 status=PARSING、ocr_status=NULL，
     * 再 enqueue）与「SUCCESS/FAILED 重识别」，但**不得覆盖已在队列/在跑的 PARSING 行**
     * （ocr_status=PENDING/RUNNING），否则会二次入队覆盖 in-flight 状态。
     * PARSING 准入条件与 {@link #markPending} 完全一致，force 只多认 SUCCESS/FAILED。</p>
     */
    public boolean markPendingForce(Long docId, String engine) {
        int rows = jdbc.update("UPDATE document SET status='PARSING', ocr_status='PENDING', "
                        + "ocr_pages_total=NULL, ocr_pages_done=" + DONE_FROM_PAGES + ", ocr_engine=?, "
                        + "ocr_fail_reason=NULL, updated_at=NOW() "
                        + "WHERE id=? AND ( status IN ('SUCCESS','FAILED') "
                        + "OR ( status='PARSING' AND (ocr_status IS NULL OR ocr_status IN ('FAILED','PARTIAL')) ) )",
                engine, docId);
        if (rows == 0) {
            log.warn("OCR force 入队被状态守卫拒绝 docId={}", docId);
            return false;
        }
        return true;
    }

    /**
     * A1-c 回退：OCR 任务运行时发现「当前无需识别」（force 上传后重启退化 auto、或文字层
     * 突然够用）—— 不落 FAILED，清掉 OCR 状态让文字层解析接管。
     *
     * <p>守卫与其它终态写一致（PARSING + 未离开 PENDING/RUNNING），否则说明状态已被别人
     * 推进过，调用方不得再提交文字层解析。{@code ocr_pages_done} 仍由页表行数派生
     * （单一来源，绝不在这里写死 0）。</p>
     */
    public boolean markNoOcrNeeded(Long docId) {
        int rows = jdbc.update("UPDATE document SET ocr_status=NULL, ocr_pages_total=NULL, "
                        + "ocr_pages_done=" + DONE_FROM_PAGES + ", ocr_fail_reason=NULL, "
                        + "updated_at=NOW() "
                        + "WHERE id=? AND status='PARSING' AND ocr_status IN ('PENDING','RUNNING')",
                docId);
        if (rows == 0) {
            log.warn("OCR 回退文字层被状态守卫拒绝（状态已变？）docId={}", docId);
            return false;
        }
        return true;
    }

    /** 渲染完成，写入实际页数并进入 RUNNING。 */
    public boolean markRunning(Long docId, int totalPages) {
        int rows = jdbc.update("UPDATE document SET ocr_status='RUNNING', ocr_pages_total=?, "
                        + "ocr_pages_done=" + DONE_FROM_PAGES + ", ocr_fail_reason=NULL, "
                        + "updated_at=NOW() "
                        + "WHERE id=? AND status='PARSING' AND ocr_status='PENDING'",
                totalPages, docId);
        return rows > 0;
    }

    /**
     * 页进度：从 V16 页表行数同步（单一来源），并显式更新 updated_at，
     * 否则被 5 分钟 RUNNING 清扫误杀。
     */
    public boolean syncProgress(Long docId) {
        int rows = jdbc.update("UPDATE document SET ocr_pages_done=" + DONE_FROM_PAGES
                        + ", updated_at=NOW() "
                        + "WHERE id=? AND status='PARSING' AND ocr_status='RUNNING'",
                docId);
        return rows > 0;
    }

    /**
     * P3：force 清页缓存后立即重派生进度。调用方必须**先删页再调用**（不能反过来，
     * 否则守卫拒绝时缓存已不可回滚）；仅在 PARSING 状态生效。
     */
    public boolean refreshDoneFromPages(Long docId) {
        int rows = jdbc.update("UPDATE document SET ocr_pages_done=" + DONE_FROM_PAGES
                        + ", updated_at=NOW() WHERE id=? AND status='PARSING'",
                docId);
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

    /** 让路/等待（未拿到租约）：回 PENDING；已完成页保留（进度由页表行数派生），重投后续跑。 */
    public boolean markWaitingPending(Long docId) {
        int rows = jdbc.update("UPDATE document SET ocr_status='PENDING', ocr_pages_total=NULL, "
                        + "ocr_pages_done=" + DONE_FROM_PAGES + ", ocr_fail_reason=NULL, updated_at=NOW() "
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
                    + "ocr_pages_done=" + DONE_FROM_PAGES + ", updated_at=NOW() "
                    + "WHERE status='PARSING' AND ocr_status='RUNNING'");
        }
        return new Takeover(running, recentPending);
    }

    /** 在线抢占：回 PENDING；已完成页保留（进度由页表行数派生），updated_at 重置。 */
    public boolean markPreemptedPending(Long docId) {
        int rows = jdbc.update("UPDATE document SET ocr_status='PENDING', ocr_pages_total=NULL, "
                        + "ocr_pages_done=" + DONE_FROM_PAGES + ", "
                        + "ocr_fail_reason='OCR 抢占后等待重试', updated_at=NOW() "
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

    /**
     * 保真复核阻断入库：**单个 UPDATE** 同时写 status/ocr_status/fail_reason/ocr_fail_reason。
     *
     * <p>ocr_status 仍是 SUCCESS/PARTIAL（页级 OCR 成败），绝不因保真复核冒充 FAILED/PARTIAL；
     * 三个原因列都来自同一个已合成的 {@code effectiveFailReason}（见 OcrTaskService
     * {@code combineOcrFailReason}），不存在“完成后再补一次 UPDATE 被清掉”的窗口。</p>
     */
    public void markFidelityBlocked(Long docId, String effectiveFailReason, String ocrStatus) {
        int rows = jdbc.update("UPDATE document SET status='FAILED', ocr_status=?, fail_reason=?, "
                        + "ocr_fail_reason=?, updated_at=NOW() WHERE id=? AND status='PARSING'",
                ocrStatus, truncate(effectiveFailReason), truncate(effectiveFailReason), docId);
        if (rows == 0) {
            log.warn("保真复核阻断入库被丢弃（状态已非解析中）docId={}", docId);
        }
    }

    private static String truncate(String s) {
        if (s == null) {
            return null;
        }
        return s.length() <= MAX_REASON ? s : s.substring(0, MAX_REASON);
    }
}