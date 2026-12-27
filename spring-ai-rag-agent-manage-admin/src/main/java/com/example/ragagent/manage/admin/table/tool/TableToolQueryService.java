package com.example.ragagent.manage.admin.table.tool;

import java.math.BigDecimal;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ResultSetExtractor;
import org.springframework.stereotype.Service;

import com.example.ragagent.manage.admin.table.TableCardRepository;
import com.example.ragagent.manage.admin.table.TableCardRepository.StoredColumn;
import com.example.ragagent.manage.admin.table.TableCardRepository.StoredTable;

/**
 * 工具只读 SQL 查询层（设计 §2/§3.1）：**只有 SELECT**、全部参数化、列名只通过 col_index 使用。
 *
 * <p>表/列校验顺序：table 属于 ctx.kbId → status EXTRACTED/PARTIAL → 至少 1 usable 列；
 * 列 = needs_review=0 且 type≠EMPTY；filter 值经 {@link ToolFilterValidator} 规整。
 * 每种查询都设 per-call 超时；结果由调用方截断。</p>
 */
@Service
public class TableToolQueryService {

    /** 单次查询返回的最大行（内部上限，防误用；工具层还会截断到 50）。 */
    static final int MAX_FETCH_ROWS = 1_000;

    /** 可分组语义组（设计 §1.6/B4）：维度/编号/时间；度量列只做指标，不做 groupBy。 */
    private static final Set<String> GROUPABLE_GROUPS = Set.of("DIM", "ID", "TIME");

    private final JdbcTemplate jdbc;
    private final TableCardRepository repository;
    private final TableToolProperties props;

    public TableToolQueryService(JdbcTemplate jdbc, TableCardRepository repository,
                                 TableToolProperties props) {
        this.jdbc = jdbc;
        this.repository = repository;
        this.props = props;
    }

    /** 表 + 全部列（已校验 kb/status/可用性）。 */
    public record ResolvedTable(StoredTable table, List<StoredColumn> columns) {
    }

    /** 列头（输出用）：name + type。 */
    public record ColumnHeader(String name, String type) {
    }

    /** 行页：columns 请求顺序；rows 元素含 rowIndex/sourceRowNo/values。 */
    public record RowPage(List<ColumnHeader> columns, List<Map<String, Object>> rows, int cells) {
    }

    /** 聚合结果（value 为数字或日期字符串）。 */
    public record GroupResult(List<Object> keys, Object value) {
    }

    /** 表校验：跨 kb/不存在 → TABLE_NOT_FOUND（不泄露存在性）；不可用 → TABLE_NOT_USABLE。 */
    public ResolvedTable requireTable(ToolContext ctx, long tableId) {
        StoredTable table = repository.findTable(tableId);
        if (table == null || ctx == null || ctx.kbId() == null
                || !ctx.kbId().equals(table.kbId())) {
            throw new ToolValidationException(ToolErrorCode.TABLE_NOT_FOUND, null);
        }
        boolean usableStatus = "EXTRACTED".equals(table.status())
                || "PARTIAL".equals(table.status());
        List<StoredColumn> columns = repository.findColumns(tableId);
        boolean anyUsable = columns.stream().anyMatch(c -> !c.needsReview()
                && !"EMPTY".equalsIgnoreCase(c.inferredType()));
        if (!usableStatus || !anyUsable) {
            throw new ToolValidationException(ToolErrorCode.TABLE_NOT_USABLE, null);
        }
        return new ResolvedTable(table, columns);
    }

    public StoredColumn requireColumn(List<StoredColumn> columns, String name) {
        StoredColumn column = ToolFilterValidator.resolveColumn(name, columns);
        if (column.needsReview() || "EMPTY".equalsIgnoreCase(column.inferredType())) {
            throw new ToolValidationException(ToolErrorCode.COLUMN_NOT_USABLE, null);
        }
        return column;
    }

    /** get_table_rows / lookup_row / rank_rows 共用：行查询。 */
    public RowPage rows(ToolContext ctx, long tableId, List<String> columnNames,
                        List<ToolFilter> filters, ToolArgs.OrderBy orderBy,
                        int limit, int offset) {
        ResolvedTable resolved = requireTable(ctx, tableId);
        if (offset > 1_000) {
            throw new ToolValidationException(ToolErrorCode.LIMIT_EXCEEDED, null);
        }
        List<StoredColumn> requested = new ArrayList<>(columnNames.size());
        for (String name : columnNames) {
            requested.add(requireColumn(resolved.columns(), name));
        }
        List<ToolFilterValidator.ResolvedFilter> resolvedFilters =
                ToolFilterValidator.validate(filters, resolved.columns());
        List<Object> params = new ArrayList<>();
        StringBuilder sql = new StringBuilder(
                "SELECT r.id, r.row_index, r.source_row_no FROM document_table_row r"
                        + " WHERE r.table_id = ? AND r.row_index >= ?");
        params.add(tableId);
        params.add(resolved.table().headerRowCount());
        appendFilters(sql, params, resolvedFilters);
        if (orderBy != null) {
            if (!"asc".equals(orderBy.dir()) && !"desc".equals(orderBy.dir())) {
                throw ToolValidationException.invalid("orderBy");
            }
            StoredColumn orderColumn = requireColumn(resolved.columns(), orderBy.column());
            if ("BOOL".equalsIgnoreCase(orderColumn.inferredType())) {
                throw new ToolValidationException(ToolErrorCode.TYPE_MISMATCH, null);
            }
            String expr = valueExpr("o", ToolFilterValidator.normalizeType(
                    orderColumn.inferredType()));
            sql.append(" ORDER BY (SELECT MIN(").append(expr)
                    .append(") FROM document_table_cell o WHERE o.row_id = r.id"
                            + " AND o.col_index = ?) IS NULL, (SELECT MIN(")
                    .append(expr)
                    .append(") FROM document_table_cell o WHERE o.row_id = r.id"
                            + " AND o.col_index = ?) ")
                    .append("desc".equals(orderBy.dir()) ? "DESC" : "ASC")
                    .append(", r.row_index ASC");
            params.add(orderColumn.colIndex());
            params.add(orderColumn.colIndex());
        } else {
            sql.append(" ORDER BY r.row_index ASC");
        }
        sql.append(" LIMIT ? OFFSET ?");
        params.add(Math.min(Math.max(1, limit), MAX_FETCH_ROWS));
        params.add(Math.max(0, offset));

        List<RowKey> keys = execute(sql.toString(), params, rs -> {
            List<RowKey> rows = new ArrayList<>();
            while (rs.next()) {
                rows.add(new RowKey(rs.getLong(1), rs.getInt(2),
                        rs.getObject(3) == null ? null : ((Number) rs.getObject(3)).intValue()));
            }
            return rows;
        });
        Map<Long, Map<Integer, CellValue>> cells = loadCells(tableId, keys, requested);
        List<ColumnHeader> headers = new ArrayList<>(requested.size());
        for (StoredColumn column : requested) {
            headers.add(new ColumnHeader(column.headerText(), column.inferredType()));
        }
        List<Map<String, Object>> out = new ArrayList<>(keys.size());
        for (RowKey key : keys) {
            Map<Integer, CellValue> rowCells = cells.getOrDefault(key.rowId(), Map.of());
            List<Object> values = new ArrayList<>(requested.size());
            for (StoredColumn column : requested) {
                CellValue cell = rowCells.get(column.colIndex());
                values.add(render(cell, ToolFilterValidator.normalizeType(column.inferredType())));
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("rowIndex", key.rowIndex());
            row.put("sourceRowNo", key.sourceRowNo());
            row.put("values", values);
            out.add(row);
        }
        return new RowPage(headers, out, out.size() * requested.size());
    }

    /** count_table_rows：COUNT(DISTINCT row_id)。 */
    public long count(ToolContext ctx, long tableId, List<ToolFilter> filters) {
        ResolvedTable resolved = requireTable(ctx, tableId);
        List<ToolFilterValidator.ResolvedFilter> resolvedFilters =
                ToolFilterValidator.validate(filters, resolved.columns());
        List<Object> params = new ArrayList<>();
        StringBuilder sql = new StringBuilder(
                "SELECT COUNT(DISTINCT r.id) FROM document_table_row r WHERE r.table_id = ?"
                        + " AND r.row_index >= ?");
        params.add(tableId);
        params.add(resolved.table().headerRowCount());
        appendFilters(sql, params, resolvedFilters);
        Long count = execute(sql.toString(), params, rs -> rs.next() ? rs.getLong(1) : 0L);
        return count == null ? 0L : count;
    }

    /** distinct_values：某列去重（返回 maxValues+1 个供调用方判截断）。 */
    public List<Object> distinct(ToolContext ctx, long tableId, String columnName,
                                 List<ToolFilter> filters, int maxValues) {
        ResolvedTable resolved = requireTable(ctx, tableId);
        StoredColumn column = requireColumn(resolved.columns(), columnName);
        List<ToolFilterValidator.ResolvedFilter> resolvedFilters =
                ToolFilterValidator.validate(filters, resolved.columns());
        String type = ToolFilterValidator.normalizeType(column.inferredType());
        List<Object> params = new ArrayList<>();
        StringBuilder sql = new StringBuilder("SELECT DISTINCT ")
                .append(valueExpr("d", type))
                .append(" FROM document_table_row r JOIN document_table_cell d"
                        + " ON d.row_id = r.id AND d.col_index = ?"
                        + " WHERE r.table_id = ? AND r.row_index >= ? AND d.value_type <> 'EMPTY'");
        params.add(column.colIndex());
        params.add(tableId);
        params.add(resolved.table().headerRowCount());
        appendFilters(sql, params, resolvedFilters);
        sql.append(" ORDER BY 1 LIMIT ?");
        params.add(Math.max(1, maxValues) + 1);
        return execute(sql.toString(), params, rs -> {
            List<Object> values = new ArrayList<>();
            while (rs.next()) {
                values.add(renderRaw(rs.getObject(1), type));
            }
            return values;
        });
    }

    /**
     * aggregate_table：groupBy 0–2 列 + count/sum/avg/min/max；只返回 group keys/数值。
     */
    public List<GroupResult> aggregate(ToolContext ctx, long tableId, String metric,
                                       String metricColumn, List<String> groupBy,
                                       List<ToolFilter> filters, int limit) {
        ResolvedTable resolved = requireTable(ctx, tableId);
        if (groupBy != null && groupBy.size() > Math.max(1, props.getMaxGroupBy())) {
            throw new ToolValidationException(ToolErrorCode.INVALID_ARGUMENT, null);
        }
        List<StoredColumn> groups = new ArrayList<>();
        if (groupBy != null) {
            for (String name : groupBy) {
                StoredColumn group = requireColumn(resolved.columns(), name);
                String groupKey = group.semanticGroup() == null ? ""
                        : group.semanticGroup().strip().toUpperCase(Locale.ROOT);
                if (!GROUPABLE_GROUPS.contains(groupKey)) {
                    throw new ToolValidationException(ToolErrorCode.COLUMN_NOT_USABLE, null);
                }
                groups.add(group);
            }
        }
        String op = metric == null ? "" : metric.toLowerCase(Locale.ROOT);
        if (!List.of("count", "sum", "avg", "min", "max").contains(op)) {
            throw ToolValidationException.invalid("metric");
        }
        StoredColumn metricCol = null;
        String metricType = null;
        if (!"count".equals(op)) {
            if (metricColumn == null || metricColumn.isBlank()) {
                throw ToolValidationException.invalid("column");
            }
            metricCol = requireColumn(resolved.columns(), metricColumn);
            metricType = ToolFilterValidator.normalizeType(metricCol.inferredType());
            boolean numeric = "NUMBER".equals(metricType) || "MONEY".equals(metricType);
            boolean dateLike = "DATE".equals(metricType) || "DATETIME".equals(metricType);
            if (("sum".equals(op) || "avg".equals(op)) && !numeric) {
                throw new ToolValidationException(ToolErrorCode.TYPE_MISMATCH, null);
            }
            if (("min".equals(op) || "max".equals(op)) && !(numeric || dateLike)) {
                throw new ToolValidationException(ToolErrorCode.TYPE_MISMATCH, null);
            }
        }
        List<ToolFilterValidator.ResolvedFilter> resolvedFilters =
                ToolFilterValidator.validate(filters, resolved.columns());
        List<Object> params = new ArrayList<>();
        StringBuilder select = new StringBuilder("SELECT ");
        StringBuilder joins = new StringBuilder();
        for (int i = 0; i < groups.size(); i++) {
            StoredColumn group = groups.get(i);
            String alias = "g" + i;
            select.append(valueExpr(alias, ToolFilterValidator.normalizeType(
                    group.inferredType()))).append(" AS k").append(i).append(", ");
            // 组键用 LEFT JOIN：缺该列的行走 null 分组（设计 §1.6「null 键保留」）
            joins.append(" LEFT JOIN document_table_cell ").append(alias)
                    .append(" ON ").append(alias).append(".row_id = r.id AND ")
                    .append(alias).append(".col_index = ?");
            params.add(group.colIndex());
        }
        String aggExpr;
        if ("count".equals(op)) {
            aggExpr = "COUNT(DISTINCT r.id)";
        } else {
            String metricExpr = valueExpr("v", metricType);
            aggExpr = switch (op) {
                case "sum" -> "SUM(" + metricExpr + ")";
                case "avg" -> "AVG(" + metricExpr + ")";
                case "min" -> "MIN(" + metricExpr + ")";
                default -> "MAX(" + metricExpr + ")";
            };
            joins.append(" JOIN document_table_cell v ON v.row_id = r.id AND v.col_index = ?");
            params.add(metricCol.colIndex());
        }
        select.append(aggExpr).append(" AS agg FROM document_table_row r").append(joins)
                .append(" WHERE r.table_id = ? AND r.row_index >= ?");
        params.add(tableId);
        params.add(resolved.table().headerRowCount());
        appendFilters(select, params, resolvedFilters);
        if (!groups.isEmpty()) {
            select.append(" GROUP BY ");
            for (int i = 0; i < groups.size(); i++) {
                if (i > 0) {
                    select.append(", ");
                }
                select.append("k").append(i);
            }
            select.append(" ORDER BY ");
            for (int i = 0; i < groups.size(); i++) {
                if (i > 0) {
                    select.append(", ");
                }
                select.append("k").append(i);
            }
        }
        select.append(" LIMIT ?");
        params.add(Math.max(1, limit));

        final String renderType = metricType;
        return execute(select.toString(), params, rs -> {
            List<GroupResult> out = new ArrayList<>();
            while (rs.next()) {
                List<Object> keys = new ArrayList<>(groups.size());
                for (int i = 0; i < groups.size(); i++) {
                    keys.add(renderRaw(rs.getObject(i + 1),
                            ToolFilterValidator.normalizeType(groups.get(i).inferredType())));
                }
                Object value;
                if ("count".equals(op)) {
                    value = rs.getLong(groups.size() + 1);
                } else {
                    value = renderAggregate(rs.getObject(groups.size() + 1), renderType);
                }
                out.add(new GroupResult(keys, value));
            }
            return out;
        });
    }

    // ===== SQL 片段（全部固定模板 + ? 参数） =====

    private static void appendFilters(StringBuilder sql, List<Object> params,
                                      List<ToolFilterValidator.ResolvedFilter> filters) {
        int index = 0;
        for (ToolFilterValidator.ResolvedFilter filter : filters) {
            String alias = "f" + index++;
            if (filter.op() == ToolFilter.Op.IS_NULL) {
                sql.append(" AND NOT EXISTS (SELECT 1 FROM document_table_cell ").append(alias)
                        .append(" WHERE ").append(alias).append(".row_id = r.id AND ")
                        .append(alias).append(".col_index = ? AND ")
                        .append(alias).append(".value_type <> 'EMPTY')");
                params.add(filter.colIndex());
                continue;
            }
            if (filter.op() == ToolFilter.Op.NOT_NULL) {
                sql.append(" AND EXISTS (SELECT 1 FROM document_table_cell ").append(alias)
                        .append(" WHERE ").append(alias).append(".row_id = r.id AND ")
                        .append(alias).append(".col_index = ? AND ")
                        .append(alias).append(".value_type <> 'EMPTY')");
                params.add(filter.colIndex());
                continue;
            }
            String expr = valueExpr(alias, filter.type());
            sql.append(" AND EXISTS (SELECT 1 FROM document_table_cell ").append(alias)
                    .append(" WHERE ").append(alias).append(".row_id = r.id AND ")
                    .append(alias).append(".col_index = ? AND ");
            params.add(filter.colIndex());
            appendCondition(sql, params, expr, filter);
            sql.append(")");
        }
    }

    private static void appendCondition(StringBuilder sql, List<Object> params, String expr,
                                        ToolFilterValidator.ResolvedFilter filter) {
        boolean dateColumn = "DATE".equals(filter.type());
        switch (filter.op()) {
            case EQ -> {
                if (dateColumn) {
                    sql.append(expr).append(" >= ? AND ").append(expr).append(" < ?");
                    addDateDayBounds(params, (LocalDate) filter.value());
                } else {
                    sql.append(expr).append(" = ?");
                    addValue(params, filter.type(), filter.value());
                }
            }
            case NE -> {
                if (dateColumn) {
                    sql.append("(").append(expr).append(" < ? OR ").append(expr)
                            .append(" >= ?)");
                    addDateDayBounds(params, (LocalDate) filter.value());
                } else {
                    sql.append(expr).append(" <> ?");
                    addValue(params, filter.type(), filter.value());
                }
            }
            case CONTAINS -> {
                sql.append(expr).append(" LIKE ? ESCAPE '\\\\'");
                params.add("%" + escapeLike((String) filter.value()) + "%");
            }
            case IN -> {
                List<?> values = (List<?>) filter.value();
                if (dateColumn) {
                    sql.append("(");
                    for (int i = 0; i < values.size(); i++) {
                        if (i > 0) {
                            sql.append(" OR ");
                        }
                        sql.append("(").append(expr).append(" >= ? AND ").append(expr)
                                .append(" < ?)");
                        addDateDayBounds(params, (LocalDate) values.get(i));
                    }
                    sql.append(")");
                } else {
                    sql.append(expr).append(" IN (");
                    for (int i = 0; i < values.size(); i++) {
                        if (i > 0) {
                            sql.append(", ");
                        }
                        sql.append("?");
                        addValue(params, filter.type(), values.get(i));
                    }
                    sql.append(")");
                }
            }
            case GT, GTE, LT, LTE -> {
                if (dateColumn) {
                    LocalDate day = (LocalDate) filter.value();
                    params.add(Timestamp.valueOf(switch (filter.op()) {
                        case GT -> day.plusDays(1).atStartOfDay();
                        case GTE -> day.atStartOfDay();
                        case LT -> day.atStartOfDay();
                        default -> day.plusDays(1).atStartOfDay();
                    }));
                    sql.append(expr).append(switch (filter.op()) {
                        case GT, GTE -> " >= ?";
                        default -> " < ?";
                    });
                } else {
                    sql.append(expr).append(switch (filter.op()) {
                        case GT -> " > ?";
                        case GTE -> " >= ?";
                        case LT -> " < ?";
                        default -> " <= ?";
                    });
                    addValue(params, filter.type(), filter.value());
                }
            }
            case BETWEEN -> {
                List<?> values = (List<?>) filter.value();
                if (dateColumn) {
                    sql.append(expr).append(" >= ? AND ").append(expr).append(" < ?");
                    params.add(Timestamp.valueOf(
                            ((LocalDate) values.get(0)).atStartOfDay()));
                    params.add(Timestamp.valueOf(
                            ((LocalDate) values.get(1)).plusDays(1).atStartOfDay()));
                } else {
                    sql.append(expr).append(" BETWEEN ? AND ?");
                    addValue(params, filter.type(), values.get(0));
                    addValue(params, filter.type(), values.get(1));
                }
            }
            default -> throw new ToolValidationException(ToolErrorCode.INVALID_ARGUMENT, null);
        }
    }

    /** DATE 按整天比较：[当天 0 点, 次日 0 点)，避免带时分秒的 value_date 漏命。 */
    private static void addDateDayBounds(List<Object> params, LocalDate day) {
        params.add(Timestamp.valueOf(day.atStartOfDay()));
        params.add(Timestamp.valueOf(day.plusDays(1).atStartOfDay()));
    }

    private static void addValue(List<Object> params, String type, Object value) {
        if ("NUMBER".equals(type) || "MONEY".equals(type)) {
            params.add(value);
        } else if ("DATE".equals(type)) {
            // DATE 只按天比较：value_date 是 DATETIME(3)，用整天边界避免时分秒影响
            LocalDateTime date = ((LocalDate) value).atStartOfDay();
            params.add(Timestamp.valueOf(date));
        } else if ("DATETIME".equals(type)) {
            params.add(Timestamp.valueOf((LocalDateTime) value));
        } else if ("BOOL".equals(type)) {
            // BOOL 比较统一走 valueExpr 的 0/1 归一化表达式；null 保持 SQL null 语义
            params.add(value == null ? null : (Boolean.TRUE.equals(value) ? 1 : 0));
        } else {
            params.add(value);
        }
    }

    private static String valueExpr(String alias, String type) {
        return switch (type) {
            case "NUMBER", "MONEY" -> alias + ".value_num";
            case "DATE", "DATETIME" -> alias + ".value_date";
            case "BOOL" -> boolExpr(alias);
            default -> alias + ".value_text";
        };
    }

    /** BOOL 单元格可能是 TRUE/FALSE/true/false/是/否/1/0，比较前统一成 1/0。 */
    private static String boolExpr(String alias) {
        String text = "LOWER(TRIM(" + alias + ".value_text))";
        return "(CASE WHEN " + text + " IN ('true','是','1') THEN 1"
                + " WHEN " + text + " IN ('false','否','0') THEN 0 END)";
    }

    private static String escapeLike(String text) {
        return text.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    // ===== 执行与渲染 =====

    private <T> T execute(String sql, List<Object> params, ResultSetExtractor<T> extractor) {
        return jdbc.query(sql, ps -> {
            bindStatement(ps, params);
        }, extractor);
    }

    private void bindStatement(PreparedStatement ps, List<Object> params) throws SQLException {
        ps.setQueryTimeout(timeoutSeconds());
        for (int i = 0; i < params.size(); i++) {
            ps.setObject(i + 1, params.get(i));
        }
    }

    private int timeoutSeconds() {
        long timeoutMs = ToolBudgetContext.callTimeoutMs(props.getPerCallMs());
        if (timeoutMs <= 0) {
            // 总预算已耗尽：不执行 SQL，直接让 Dispatcher 映射成 BUDGET_EXCEEDED
            throw new ToolValidationException(ToolErrorCode.BUDGET_EXCEEDED, null);
        }
        return Math.max(1, (int) Math.ceil(timeoutMs / 1000.0));
    }

    private record RowKey(long rowId, int rowIndex, Integer sourceRowNo) {
    }

    private record CellValue(String type, String text, BigDecimal num, Timestamp date,
                             Long epochMs) {
    }

    private Map<Long, Map<Integer, CellValue>> loadCells(long tableId, List<RowKey> rows,
                                                        List<StoredColumn> columns) {
        if (rows.isEmpty() || columns.isEmpty()) {
            return Map.of();
        }
        List<Object> params = new ArrayList<>(rows.size() + columns.size() + 1);
        StringBuilder sql = new StringBuilder(
                "SELECT row_id, col_index, value_type, value_text, value_num, value_date,"
                        + " value_epoch_ms FROM document_table_cell WHERE table_id = ?"
                        + " AND row_id IN (");
        params.add(tableId);
        for (int i = 0; i < rows.size(); i++) {
            if (i > 0) {
                sql.append(", ");
            }
            sql.append("?");
            params.add(rows.get(i).rowId());
        }
        sql.append(") AND col_index IN (");
        for (int i = 0; i < columns.size(); i++) {
            if (i > 0) {
                sql.append(", ");
            }
            sql.append("?");
            params.add(columns.get(i).colIndex());
        }
        sql.append(")");
        Map<Long, Map<Integer, CellValue>> map = new LinkedHashMap<>();
        execute(sql.toString(), params, rs -> {
            while (rs.next()) {
                long rowId = rs.getLong(1);
                int col = rs.getInt(2);
                CellValue cell = new CellValue(rs.getString(3), rs.getString(4),
                        rs.getBigDecimal(5), rs.getTimestamp(6),
                        rs.getObject(7) == null ? null
                                : ((Number) rs.getObject(7)).longValue());
                map.computeIfAbsent(rowId, key -> new LinkedHashMap<>()).put(col, cell);
            }
            return null;
        });
        return map;
    }

    /** 单元格 → JSON 值（TEXT/BIGNUM→string、DATE→ISO、BOOL→true/false、null 保留）。 */
    static Object render(CellValue cell, String type) {
        if (cell == null || "EMPTY".equals(cell.type())) {
            return null;
        }
        return switch (type) {
            case "NUMBER", "MONEY" -> cell.num() == null ? null : decimalJson(cell.num());
            case "DATE" -> cell.date() == null ? null : cell.date().toLocalDateTime()
                    .toLocalDate().toString();
            case "DATETIME" -> cell.date() == null ? null : cell.date().toLocalDateTime().toString();
            case "BOOL" -> boolJson(cell.text());
            default -> cell.text();
        };
    }

    static Object renderRaw(Object value, String type) {
        if (value == null) {
            return null;
        }
        if (value instanceof BigDecimal decimal) {
            return decimalJson(decimal);
        }
        // MySQL 对 MIN/MAX(date) 可能直接给 LocalDateTime（不是 Timestamp）：DATE 必须截到日，
        // DATETIME 保留时间——保证 rows/distinct/aggregate 三种出口一致。
        if (value instanceof LocalDateTime dateTime) {
            return "DATETIME".equals(type) ? dateTime.toString()
                    : dateTime.toLocalDate().toString();
        }
        if (value instanceof Timestamp timestamp) {
            return "DATETIME".equals(type) ? timestamp.toLocalDateTime().toString()
                    : timestamp.toLocalDateTime().toLocalDate().toString();
        }
        if (value instanceof java.sql.Date date) {
            return date.toLocalDate().toString();
        }
        if ("BOOL".equals(type)) {
            return boolJson(String.valueOf(value));
        }
        return value;
    }

    /** BOOL 文本容错：TRUE/true/是/1 → true；FALSE/false/否/0 → false；无法识别保留原文。 */
    private static Object boolJson(String text) {
        if (text == null) {
            return null;
        }
        String normalized = text.strip().toLowerCase(Locale.ROOT);
        if ("true".equals(normalized) || "是".equals(normalized) || "1".equals(normalized)) {
            return Boolean.TRUE;
        }
        if ("false".equals(normalized) || "否".equals(normalized) || "0".equals(normalized)) {
            return Boolean.FALSE;
        }
        return text;
    }

    private static Object renderAggregate(Object value, String type) {
        if (value == null) {
            return null;
        }
        if (value instanceof BigDecimal decimal) {
            return decimalJson(decimal);
        }
        return renderRaw(value, type);
    }

    /** 超过 15 位有效数字以字符串输出（避免 JS 精度丢失），其余 number。 */
    private static Object decimalJson(BigDecimal value) {
        BigDecimal stripped = value.stripTrailingZeros();
        if (stripped.scale() < 0) {
            stripped = stripped.setScale(0);   // 200.0000 → 200（避免 2E+2）
        }
        if (stripped.precision() > 15) {
            return stripped.toPlainString();
        }
        return stripped;
    }
}