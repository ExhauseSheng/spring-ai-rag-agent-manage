package com.example.ragagent.manage.admin.table;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;

/**
 * A6/A7 卡片与检索的 DB 只读入口（DB 是权威；卡片只是派生物）。
 *
 * <p>只读，不写任何表；所有查询都带 {@code kb_id} / {@code status IN ('EXTRACTED','PARTIAL')}
 * / {@code needs_review=0} 过滤，保证已删/不可用的表不会被卡片或检索“复活”。</p>
 */
@Service
public class TableCardRepository {

    /** 可出卡/可被检索的表状态（A3/A5 列级语义）。 */
    static final String USABLE_STATUS = "('EXTRACTED','PARTIAL')";

    /** 意图门/发现的只读查询超时（秒）：gate 在 8s 预算内，不能被单条 SQL 拖死（B5 P3）。 */
    static final int GATE_SQL_TIMEOUT_SECONDS = 2;

    private final JdbcTemplate jdbc;

    public TableCardRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public record StoredTable(long tableId, long kbId, long docId, String caption,
                              String sourceRef, String sheetName, int headerRowCount,
                              int dataRowCount, String status, int schemaVersion) {
    }

    public record StoredColumn(int colIndex, String headerText, String normalizedName,
                               String inferredType, String semanticGroup, boolean needsReview) {
    }

    /** 检索返回的元数据（不含样例/行内容）。 */
    public record TableMeta(StoredTable table, List<StoredColumn> columns) {
    }

    /** 按 doc + tableIds 取可用表（reparse 后旧 id 不会返回）。 */
    public List<StoredTable> findTables(long docId, List<Long> tableIds) {
        if (tableIds == null || tableIds.isEmpty()) {
            return List.of();
        }
        String placeholders = String.join(",", java.util.Collections.nCopies(tableIds.size(), "?"));
        List<Object> args = new ArrayList<>(tableIds.size() + 1);
        args.add(docId);
        args.addAll(tableIds);
        return jdbc.query("SELECT id, kb_id, doc_id, caption, source_ref, sheet_name,"
                        + " header_row_count, data_row_count, status, schema_version"
                        + " FROM document_table WHERE doc_id = ? AND status IN " + USABLE_STATUS
                        + " AND id IN (" + placeholders + ") ORDER BY table_index",
                (rs, rowNum) -> mapTable(rs), args.toArray());
    }

    public StoredTable findTable(long tableId) {
        List<StoredTable> rows = jdbc.query(
                "SELECT id, kb_id, doc_id, caption, source_ref, sheet_name, header_row_count,"
                        + " data_row_count, status, schema_version FROM document_table"
                        + " WHERE id = ?", (rs, rowNum) -> mapTable(rs), tableId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private static StoredTable mapTable(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new StoredTable(rs.getLong("id"), rs.getLong("kb_id"), rs.getLong("doc_id"),
                rs.getString("caption"), rs.getString("source_ref"), rs.getString("sheet_name"),
                rs.getInt("header_row_count"), rs.getInt("data_row_count"),
                rs.getString("status"), rs.getInt("schema_version"));
    }

    public List<StoredColumn> findColumns(long tableId) {
        return jdbc.query("SELECT col_index, header_text, normalized_name, inferred_type,"
                        + " semantic_group, needs_review FROM document_table_column"
                        + " WHERE table_id = ? ORDER BY col_index",
                (rs, rowNum) -> new StoredColumn(rs.getInt("col_index"),
                        rs.getString("header_text"), rs.getString("normalized_name"),
                        rs.getString("inferred_type"), rs.getString("semantic_group"),
                        rs.getInt("needs_review") == 1), tableId);
    }

    /**
     * 取安全列的示例值（每列去重、最多 limit 个；只取数据行）。
     */
    public Map<Integer, List<String>> findSamples(long tableId, int headerRowCount,
                                                  Set<Integer> colIndexes, int limit) {
        Map<Integer, List<String>> out = new LinkedHashMap<>();
        if (colIndexes == null || colIndexes.isEmpty()) {
            return out;
        }
        Map<Integer, Set<String>> seen = new LinkedHashMap<>();
        jdbc.query("SELECT col_index, value_text FROM document_table_cell"
                        + " WHERE table_id = ? AND row_index >= ? AND value_text IS NOT NULL"
                        + " AND value_type <> 'EMPTY' ORDER BY row_index, col_index",
                rs -> {
                    int col = rs.getInt("col_index");
                    if (!colIndexes.contains(col)) {
                        return;
                    }
                    String value = rs.getString("value_text");
                    if (value == null || value.isBlank()) {
                        return;
                    }
                    Set<String> values = seen.computeIfAbsent(col, k -> new LinkedHashSet<>());
                    if (values.size() < Math.max(1, limit)) {
                        values.add(value.strip());
                    }
                }, tableId, headerRowCount);
        for (Map.Entry<Integer, Set<String>> entry : seen.entrySet()) {
            out.put(entry.getKey(), new ArrayList<>(entry.getValue()));
        }
        return out;
    }

    /** 该 kb 下所有可用表（reconcile 用）。 */
    public List<StoredTable> findUsableTables(long kbId) {
        return queryRows("SELECT id, kb_id, doc_id, caption, source_ref, sheet_name,"
                        + " header_row_count, data_row_count, status, schema_version"
                        + " FROM document_table WHERE kb_id = ? AND status IN " + USABLE_STATUS
                        + " ORDER BY id", (rs, rowNum) -> mapTable(rs), kbId);
    }

    /** 该 kb 下所有 usable 列（意图门判断「学号/金额」等列是否存在；只读、无值）。 */
    public List<StoredColumn> findUsableColumns(long kbId) {
        return queryRows("SELECT c.col_index, c.header_text, c.normalized_name,"
                        + " c.inferred_type, c.semantic_group, c.needs_review"
                        + " FROM document_table t JOIN document_table_column c"
                        + " ON c.table_id = t.id WHERE t.kb_id = ? AND t.status IN "
                        + USABLE_STATUS + " AND c.needs_review = 0"
                        + " ORDER BY t.id, c.col_index LIMIT 2000",
                (rs, rowNum) -> new StoredColumn(rs.getInt("col_index"),
                        rs.getString("header_text"), rs.getString("normalized_name"),
                        rs.getString("inferred_type"), rs.getString("semantic_group"),
                        rs.getInt("needs_review") == 1), kbId);
    }

    /**
     * 精确路候选（caption 归一化 exact/contains → 0.85；列 normalized exact → 0.80；
     * header contains → 0.70）。只查当前 kb、可用状态、needs_review=0 列。
     */
    public Map<Long, Double> exactCandidates(long kbId, String normalizedQuery, int limit) {
        Map<Long, Double> scores = new LinkedHashMap<>();
        if (normalizedQuery == null || normalizedQuery.isBlank()) {
            return scores;
        }
        String like = "%" + escapeLike(normalizedQuery) + "%";
        // P2-4：caption 精确路必须**SQL 侧过滤**（LIKE）再打分，不能先 LIMIT 再 Java 过滤——
        // 表多时目标表在第 25 位也会被截断。上限 5000 仅作防御。
        List<Map<String, Object>> captionRows = queryMaps(
                "SELECT id, caption FROM document_table WHERE kb_id = ? AND status IN "
                        + USABLE_STATUS + " AND caption LIKE ? ESCAPE '\\\\' LIMIT 5000",
                kbId, like);
        for (Map<String, Object> row : captionRows) {
            Object caption = row.get("caption");
            String norm = TableDictionaryProperties.normalize(
                    caption == null ? null : String.valueOf(caption));
            if (norm.isEmpty()) {
                continue;
            }
            if (norm.equals(normalizedQuery) || norm.contains(normalizedQuery)) {
                scores.merge(((Number) row.get("id")).longValue(), 0.85, Math::max);
            }
        }
        List<Map<String, Object>> columnRows = queryMaps(
                "SELECT DISTINCT t.id AS table_id, c.normalized_name, c.header_text"
                        + " FROM document_table t JOIN document_table_column c ON c.table_id = t.id"
                        + " WHERE t.kb_id = ? AND t.status IN " + USABLE_STATUS
                        + " AND c.needs_review = 0 AND (c.normalized_name = ?"
                        + " OR c.header_text LIKE ? ESCAPE '\\\\') LIMIT ?",
                kbId, normalizedQuery, like, Math.max(1, limit) * 8);
        for (Map<String, Object> row : columnRows) {
            long tableId = ((Number) row.get("table_id")).longValue();
            String normalized = row.get("normalized_name") == null ? ""
                    : String.valueOf(row.get("normalized_name"));
            if (normalized.equals(normalizedQuery)) {
                scores.merge(tableId, 0.80, Math::max);
            } else {
                scores.merge(tableId, 0.70, Math::max);
            }
        }
        return scores;
    }

    /** 检索最终校验：table 必须属于该 kb、状态可用、且至少 1 个 needs_review=0 列。 */
    public TableMeta findValidTable(long tableId, long kbId) {
        StoredTable table = findTable(tableId);
        if (table == null || table.kbId() != kbId || !table.status().equals("EXTRACTED")
                && !table.status().equals("PARTIAL")) {
            return null;
        }
        List<StoredColumn> columns = findColumns(tableId);
        boolean anyUsable = columns.stream()
                .anyMatch(c -> !c.needsReview() && !"EMPTY".equalsIgnoreCase(c.inferredType()));
        return anyUsable ? new TableMeta(table, columns) : null;
    }

    /** 某 doc 的任一张可用表（用于失败时反查 kb，做 pending 对账）。 */
    public StoredTable findTableByDoc(long docId) {
        List<StoredTable> rows = jdbc.query(
                "SELECT id, kb_id, doc_id, caption, source_ref, sheet_name, header_row_count,"
                        + " data_row_count, status, schema_version FROM document_table"
                        + " WHERE doc_id = ? AND status IN " + USABLE_STATUS
                        + " ORDER BY table_index LIMIT 1", (rs, rowNum) -> mapTable(rs), docId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** 某 doc 的卡片 id（reconcile/reparse 用），不依赖 Milvus 的本地权威列表。 */
    public List<Long> findTableIdsByDoc(long docId) {
        return jdbc.queryForList("SELECT id FROM document_table WHERE doc_id = ?"
                + " AND status IN " + USABLE_STATUS + " ORDER BY id", Long.class, docId);
    }

    // ===== 只读查询（带 gate 级超时） =====

    private <T> List<T> queryRows(String sql, RowMapper<T> mapper, Object... args) {
        return jdbc.query(sql, ps -> bind(ps, args), rs -> {
            List<T> rows = new ArrayList<>();
            int rowNum = 0;
            while (rs.next()) {
                rows.add(mapper.mapRow(rs, rowNum++));
            }
            return rows;
        });
    }

    private List<Map<String, Object>> queryMaps(String sql, Object... args) {
        return jdbc.query(sql, ps -> bind(ps, args), rs -> {
            java.sql.ResultSetMetaData meta = rs.getMetaData();
            List<Map<String, Object>> rows = new ArrayList<>();
            while (rs.next()) {
                Map<String, Object> row = new LinkedHashMap<>();
                for (int i = 1; i <= meta.getColumnCount(); i++) {
                    row.put(meta.getColumnLabel(i), rs.getObject(i));
                }
                rows.add(row);
            }
            return rows;
        });
    }

    private static void bind(java.sql.PreparedStatement ps, Object... args)
            throws java.sql.SQLException {
        ps.setQueryTimeout(GATE_SQL_TIMEOUT_SECONDS);
        for (int i = 0; i < args.length; i++) {
            ps.setObject(i + 1, args[i]);
        }
    }

    private static String escapeLike(String text) {
        return text.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }
}