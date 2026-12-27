package com.example.ragagent.manage.admin.table.tool;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import com.example.ragagent.manage.admin.table.TableCardRepository.StoredColumn;

/**
 * filter 白名单与类型校验（设计 §2）：**只允许** op 白名单、同型标量/数组、filters ≤5、
 * in ≤20、between=2；列解析按 header/normalized 精确匹配（歧义/不存在/review 均拒绝）。
 *
 * <p>校验通过后输出 {@link ResolvedFilter}（col_index + 类型 + 规整值），供查询层拼参数化 SQL；
 * 本类**不拼接任何 SQL**，也不接受模型传入的列表达式/order by 片段。</p>
 */
public final class ToolFilterValidator {

    /** 单工具 filters 上限（设计 §1.1）。 */
    public static final int MAX_FILTERS = 5;
    /** in 数组上限。 */
    public static final int MAX_IN = 20;

    private static final Set<String> NUMERIC = Set.of("NUMBER", "MONEY");
    private static final Set<String> DATE_TYPES = Set.of("DATE", "DATETIME");

    private ToolFilterValidator() {
    }

    /** 校验后的筛选：colIndex 已解析，value 已按列类型规整。 */
    public record ResolvedFilter(int colIndex, String type, ToolFilter.Op op, Object value) {
    }

    /**
     * @param filters 模型传入的 filters（可空）
     * @param columns 表列（含 review 列；本方法负责拒绝 review/EMPTY）
     */
    public static List<ResolvedFilter> validate(List<ToolFilter> filters,
                                                List<StoredColumn> columns) {
        if (filters == null || filters.isEmpty()) {
            return List.of();
        }
        if (filters.size() > MAX_FILTERS) {
            throw new ToolValidationException(ToolErrorCode.FILTER_LIMIT, "筛选条件过多");
        }
        List<ResolvedFilter> out = new ArrayList<>(filters.size());
        for (ToolFilter filter : filters) {
            if (filter == null) {
                throw ToolValidationException.invalid("filters");
            }
            StoredColumn column = resolveColumn(filter.column(), columns);
            if (column.needsReview() || "EMPTY".equalsIgnoreCase(column.inferredType())) {
                throw new ToolValidationException(ToolErrorCode.COLUMN_NOT_USABLE, null);
            }
            ToolFilter.Op op = ToolFilter.Op.fromWire(filter.op());
            if (op == null) {
                throw ToolValidationException.invalid("op");
            }
            String type = normalizeType(column.inferredType());
            Object value = convertValue(filter.value(), op, type);
            out.add(new ResolvedFilter(column.colIndex(), type, op, value));
        }
        return out;
    }

    /** 列解析：header_text 或 normalized_name **精确**匹配；歧义/不存在都拒绝。 */
    public static StoredColumn resolveColumn(String name, List<StoredColumn> columns) {
        if (name == null || name.isBlank() || name.length() > 128) {
            throw ToolValidationException.invalid("column");
        }
        String target = name.strip();
        List<StoredColumn> matches = new ArrayList<>(2);
        for (StoredColumn column : columns) {
            if (target.equals(column.headerText()) || target.equals(column.normalizedName())) {
                matches.add(column);
            }
        }
        if (matches.isEmpty()) {
            throw new ToolValidationException(ToolErrorCode.COLUMN_NOT_FOUND, null);
        }
        for (StoredColumn candidate : matches) {
            if (matches.stream().anyMatch(other -> other.colIndex() != candidate.colIndex())) {
                throw new ToolValidationException(ToolErrorCode.COLUMN_AMBIGUOUS, null);
            }
        }
        return matches.get(0);
    }

    static String normalizeType(String inferredType) {
        String type = inferredType == null ? "TEXT"
                : inferredType.strip().toUpperCase(Locale.ROOT);
        return switch (type) {
            case "NUMBER", "MONEY", "DATE", "DATETIME", "BOOL", "TEXT" -> type;
            default -> "TEXT";
        };
    }

    /** 按 op/类型规整 value；不匹配 → TYPE_MISMATCH（不执行 SQL）。 */
    static Object convertValue(Object raw, ToolFilter.Op op, String type) {
        switch (op) {
            case IS_NULL, NOT_NULL -> {
                return null;
            }
            case IN -> {
                if (!(raw instanceof List<?> values) || values.isEmpty()
                        || values.size() > MAX_IN) {
                    throw new ToolValidationException(ToolErrorCode.TYPE_MISMATCH, null);
                }
                List<Object> converted = new ArrayList<>(values.size());
                for (Object item : values) {
                    converted.add(convertScalar(item, type));
                }
                return List.copyOf(converted);
            }
            case BETWEEN -> {
                if (!(raw instanceof List<?> values) || values.size() != 2) {
                    throw new ToolValidationException(ToolErrorCode.TYPE_MISMATCH, null);
                }
                if (!(NUMERIC.contains(type) || DATE_TYPES.contains(type))) {
                    throw new ToolValidationException(ToolErrorCode.TYPE_MISMATCH, null);
                }
                return List.of(convertScalar(values.get(0), type),
                        convertScalar(values.get(1), type));
            }
            case CONTAINS -> {
                if (!"TEXT".equals(type) || !(raw instanceof String text)
                        || text.isBlank() || text.length() > 128) {
                    throw new ToolValidationException(ToolErrorCode.TYPE_MISMATCH, null);
                }
                return text;
            }
            case EQ, NE -> {
                return convertScalar(raw, type);
            }
            case GT, GTE, LT, LTE -> {
                if (!(NUMERIC.contains(type) || DATE_TYPES.contains(type))) {
                    throw new ToolValidationException(ToolErrorCode.TYPE_MISMATCH, null);
                }
                return convertScalar(raw, type);
            }
            default -> throw ToolValidationException.invalid("op");
        }
    }

    private static Object convertScalar(Object raw, String type) {
        if (raw == null) {
            return null;
        }
        try {
            return switch (type) {
                case "NUMBER", "MONEY" -> toDecimal(raw);
                case "DATE" -> toDate(raw);
                case "DATETIME" -> toDateTime(raw);
                case "BOOL" -> toBoolean(raw);
                default -> {
                    if (raw instanceof String text) {
                        yield text;
                    }
                    if (raw instanceof Number || raw instanceof Boolean) {
                        yield String.valueOf(raw);
                    }
                    throw new ToolValidationException(ToolErrorCode.TYPE_MISMATCH, null);
                }
            };
        } catch (ToolValidationException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new ToolValidationException(ToolErrorCode.TYPE_MISMATCH, null);
        }
    }

    private static BigDecimal toDecimal(Object raw) {
        if (raw instanceof BigDecimal decimal) {
            if (decimal.scale() > 10 || decimal.precision() - decimal.scale() > 28) {
                throw new ToolValidationException(ToolErrorCode.TYPE_MISMATCH, null);
            }
            return decimal;
        }
        if (raw instanceof Integer || raw instanceof Long || raw instanceof Short) {
            return BigDecimal.valueOf(((Number) raw).longValue());
        }
        if (raw instanceof Double || raw instanceof Float) {
            double value = ((Number) raw).doubleValue();
            if (Double.isNaN(value) || Double.isInfinite(value)) {
                throw new ToolValidationException(ToolErrorCode.TYPE_MISMATCH, null);
            }
            return BigDecimal.valueOf(value);
        }
        if (raw instanceof String text) {
            String normalized = text.strip();
            if (normalized.isEmpty() || normalized.length() > 40) {
                throw new ToolValidationException(ToolErrorCode.TYPE_MISMATCH, null);
            }
            try {
                return guard(new BigDecimal(normalized));
            } catch (NumberFormatException e) {
                throw new ToolValidationException(ToolErrorCode.TYPE_MISMATCH, null);
            }
        }
        throw new ToolValidationException(ToolErrorCode.TYPE_MISMATCH, null);
    }

    /** 小数位 ≤10、整数位 ≤28（DECIMAL(38,10)），超出按类型不匹配拒绝。 */
    private static BigDecimal guard(BigDecimal decimal) {
        if (decimal.scale() > 10 || decimal.precision() - decimal.scale() > 28) {
            throw new ToolValidationException(ToolErrorCode.TYPE_MISMATCH, null);
        }
        return decimal;
    }

    private static LocalDate toDate(Object raw) {
        if (raw instanceof LocalDate date) {
            return date;
        }
        if (raw instanceof String text) {
            try {
                return LocalDate.parse(text.strip());
            } catch (DateTimeParseException e) {
                throw new ToolValidationException(ToolErrorCode.TYPE_MISMATCH, null);
            }
        }
        throw new ToolValidationException(ToolErrorCode.TYPE_MISMATCH, null);
    }

    private static LocalDateTime toDateTime(Object raw) {
        if (raw instanceof LocalDateTime dateTime) {
            return dateTime;
        }
        if (raw instanceof String text) {
            String value = text.strip();
            try {
                return LocalDateTime.parse(value);
            } catch (DateTimeParseException ignored) {
                try {
                    return OffsetDateTime.parse(value).toLocalDateTime();
                } catch (DateTimeParseException e) {
                    throw new ToolValidationException(ToolErrorCode.TYPE_MISMATCH, null);
                }
            }
        }
        throw new ToolValidationException(ToolErrorCode.TYPE_MISMATCH, null);
    }

    private static Boolean toBoolean(Object raw) {
        if (raw instanceof Boolean bool) {
            return bool;
        }
        if (raw instanceof Integer || raw instanceof Long || raw instanceof Short) {
            long value = ((Number) raw).longValue();
            if (value == 1L) {
                return Boolean.TRUE;
            }
            if (value == 0L) {
                return Boolean.FALSE;
            }
        }
        if (raw instanceof String text) {
            String value = text.strip().toLowerCase(Locale.ROOT);
            if ("true".equals(value) || "是".equals(value) || "1".equals(value)) {
                return Boolean.TRUE;
            }
            if ("false".equals(value) || "否".equals(value) || "0".equals(value)) {
                return Boolean.FALSE;
            }
        }
        throw new ToolValidationException(ToolErrorCode.TYPE_MISMATCH, null);
    }
}