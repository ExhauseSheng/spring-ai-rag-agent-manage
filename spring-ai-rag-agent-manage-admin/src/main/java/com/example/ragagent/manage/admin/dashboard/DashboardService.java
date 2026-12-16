package com.example.ragagent.manage.admin.dashboard;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import com.example.ragagent.manage.admin.dashboard.dto.DashboardOverview;
import com.example.ragagent.manage.admin.dashboard.dto.DashboardOverview.FailedDocument;
import com.example.ragagent.manage.admin.dashboard.dto.DashboardOverview.RecentDocument;
import com.example.ragagent.manage.admin.knowledge.KbVisibilityPolicy;

/**
 * 首页概览（M5-T2）：4 个计数 + 最近 5 条上传 + 失败文档弹窗数据。
 *
 * <p>纯只读，无事务、无迁移。所有查询都从
 * {@link KbVisibilityPolicy#visibleKbIdsSql(KbVisibilityPolicy.Scope)} 取可见库范围，
 * 与知识库列表/分页同源，避免"列表看不到的库却进了统计"。</p>
 */
@Service
public class DashboardService {

    private final JdbcTemplate jdbc;

    public DashboardService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public DashboardOverview overview() {
        KbVisibilityPolicy.Scope scope = KbVisibilityPolicy.current();
        // 认证主体异常（无 uid 的普通用户）按零数据兜底，绝不退化成全量可见
        if (!scope.admin() && scope.uid() == null) {
            return empty();
        }

        String visibleKbIds = KbVisibilityPolicy.visibleKbIdsSql(scope);
        List<Object> scopeArgs = KbVisibilityPolicy.visibleKbIdsArgs(scope);

        int kbCount = count("SELECT COUNT(*) FROM knowledge_base kb WHERE kb.id IN ("
                + visibleKbIds + ")", scopeArgs);
        int docCount = count("SELECT COUNT(*) FROM document d WHERE d.kb_id IN ("
                + visibleKbIds + ")", scopeArgs);
        int docFailedCount = count("SELECT COUNT(*) FROM document d WHERE d.kb_id IN ("
                + visibleKbIds + ") AND d.status = 'FAILED'", scopeArgs);
        int todayQaCount = todayQaCount(scope);

        return new DashboardOverview(kbCount, docCount, docFailedCount, todayQaCount,
                recentDocuments(visibleKbIds, scopeArgs),
                failedDocuments(visibleKbIds, scopeArgs));
    }

    private int count(String sql, List<Object> args) {
        Long n = jdbc.queryForObject(sql, Long.class, args.toArray());
        // int 是契约要求；极端数据量下钳制而非溢出 500
        return n == null ? 0 : (int) Math.min(n, Integer.MAX_VALUE);
    }

    /**
     * 今日问答次数（已定口径）：USER + 非 synthetic + timestamp >= 今日 0 点。
     * 管理员全量；普通用户仅本人会话，前缀必须带尾部横杠（防 uid=1 吞 uid=12）。
     */
    private int todayQaCount(KbVisibilityPolicy.Scope scope) {
        StringBuilder sql = new StringBuilder(
                "SELECT COUNT(*) FROM ai_session_event "
                        + "WHERE message_type = 'USER' AND synthetic = 0 AND `timestamp` >= CURDATE()");
        List<Object> args = new ArrayList<>();
        if (!scope.admin()) {
            sql.append(" AND session_id LIKE ?");
            args.add("chat-" + scope.uid() + "-%");
        }
        Long n = jdbc.queryForObject(sql.toString(), Long.class, args.toArray());
        return n == null ? 0 : (int) Math.min(n, Integer.MAX_VALUE);
    }

    private List<RecentDocument> recentDocuments(String visibleKbIds, List<Object> args) {
        return jdbc.query(
                "SELECT d.id, d.filename, d.kb_id, kb.name AS kb_name, d.status, d.created_at "
                        + "FROM document d JOIN knowledge_base kb ON kb.id = d.kb_id "
                        + "WHERE d.kb_id IN (" + visibleKbIds + ") "
                        + "ORDER BY d.created_at DESC, d.id DESC LIMIT 5",
                (rs, i) -> new RecentDocument(
                        rs.getLong("id"),
                        rs.getString("filename"),
                        rs.getLong("kb_id"),
                        rs.getString("kb_name"),
                        rs.getString("status"),
                        toLocal(rs.getTimestamp("created_at"))),
                args.toArray());
    }

    private List<FailedDocument> failedDocuments(String visibleKbIds, List<Object> args) {
        return jdbc.query(
                "SELECT d.id, d.filename, d.kb_id, kb.name AS kb_name, d.fail_reason, d.created_at "
                        + "FROM document d JOIN knowledge_base kb ON kb.id = d.kb_id "
                        + "WHERE d.kb_id IN (" + visibleKbIds + ") AND d.status = 'FAILED' "
                        + "ORDER BY d.created_at DESC, d.id DESC LIMIT 100",
                (rs, i) -> new FailedDocument(
                        rs.getLong("id"),
                        rs.getString("filename"),
                        rs.getLong("kb_id"),
                        rs.getString("kb_name"),
                        rs.getString("fail_reason"),
                        toLocal(rs.getTimestamp("created_at"))),
                args.toArray());
    }

    private static LocalDateTime toLocal(Timestamp ts) {
        return ts == null ? null : ts.toLocalDateTime();
    }

    private static DashboardOverview empty() {
        return new DashboardOverview(0, 0, 0, 0, List.of(), List.of());
    }
}