package com.example.ragagent.manage.admin.table;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import com.example.ragagent.manage.admin.common.LogSafe;

/**
 * A5 列分析：归一 → 字典匹配（KB 覆盖 > 种子精确 > 包含）→ 类型推断 → 分组列 → 置信度/review，
 * 最后按需走默认关的 LLM 兜底。
 *
 * <p><b>隐私</b>：外发只含表头 + 最多 3 个脱敏样例（{@link ColumnSampleMasker}）；不发 kb_id/文件名/
 * caption/行号；日志只记列号与稳定原因码，不落表头/样例原文。</p>
 */
@Service
public class ColumnAnalysisService {

    private static final Logger log = LoggerFactory.getLogger(ColumnAnalysisService.class);

    /** 类型判定用到的值类型集合。 */
    private static final Set<String> BOOL_VALUES = Set.of(
            "是", "否", "y", "n", "true", "false", "0", "1", "对", "错", "有", "无");
    private static final Pattern NUMBER_TEXT = Pattern.compile("^-?\\d{1,15}(\\.\\d+)?$");
    private static final Pattern MONEY_TEXT = Pattern.compile("^[¥$€£]\\s?-?\\d[\\d,]*(\\.\\d+)?$");
    private static final Pattern DATE_TEXT = Pattern.compile(
            "^\\d{4}[-/]\\d{1,2}([-/]\\d{1,2})?([ T]\\d{1,2}:\\d{2}(:\\d{2})?)?$");
    private static final Pattern TIME_TEXT = Pattern.compile("^\\d{1,2}:\\d{2}(:\\d{2})?$");

    private final JdbcTemplate jdbc;
    private final ColumnDictionary dictionary;
    private final TableDictionaryProperties props;
    private final List<ColumnDictionaryLlmClient> llmClients;
    private final Map<String, ColumnDictionaryLlmClient.Suggestion> llmCache =
            new LinkedHashMap<>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(
                        Map.Entry<String, ColumnDictionaryLlmClient.Suggestion> eldest) {
                    return size() > Math.max(1, props.getLlm().getCacheSize());
                }
            };

    public ColumnAnalysisService(JdbcTemplate jdbc, ColumnDictionary dictionary,
                                 TableDictionaryProperties props,
                                 List<ColumnDictionaryLlmClient> llmClients) {
        this.jdbc = jdbc;
        this.dictionary = dictionary;
        this.props = props;
        this.llmClients = llmClients == null ? List.of() : List.copyOf(llmClients);
    }

    /** 单列分析结果（落 document_table_column）。 */
    public record ColumnAnalysis(int colIndex, String normalizedName, String inferredType,
                                 BigDecimal typeConfidence, String semanticGroup,
                                 BigDecimal groupConfidence, String dictionarySource,
                                 String dictionaryReason, boolean needsReview, String align) {

        /** 可用列（P1-1 定论）：无 review、类型明确（非 MIXED/EMPTY）才可被工具/卡片直接使用。 */
        public boolean usable() {
            return !needsReview && !"MIXED".equals(inferredType) && !"EMPTY".equals(inferredType);
        }
    }

    /**
     * 表级分析结果。
     *
     * @param usableCount 可用列数（驱动表 status/table_count）
     * @param reviewCount 待确认列数
     */
    public record TableAnalysis(List<ColumnAnalysis> columns, double tableConfidence,
                                int usableCount, int reviewCount) {

        public boolean needsReview() {
            return reviewCount > 0;
        }
    }

    private record KbOverride(String canonical, String type, String group) {
    }

    /**
     * 分析一张表：规则优先，LLM 兜底仅在开关开 + needs_review + 有表头时触发。
     */
    public TableAnalysis analyze(Long kbId, TableBlock block) {
        Map<String, KbOverride> overrides = loadOverrides(kbId);
        int cols = block.columnCount();
        int dataRows = Math.max(0, block.rows().size() - block.headerRowCount());
        int sampleLimit = Math.max(1, props.getTypeSampleSize());
        List<ColumnAnalysis> columns = new ArrayList<>(cols);
        int llmCalls = 0;
        for (int c = 0; c < cols; c++) {
            String headerText = headerOf(block, c);
            String normalized = TableDictionaryProperties.normalize(headerText);
            Match match = resolveMatch(normalized, overrides);
            boolean piiColumn = ColumnSampleMasker.isPiiHeader(headerText);
            List<TableCell> samples = samplesOf(block, c, sampleLimit);
            Stats stats = stats(samples, piiColumn);
            String inferredType = inferType(stats, match);
            boolean conflict = stats.conflict;
            double dictionaryMatch = switch (match.source()) {
                case "KB_OVERRIDE" -> 1.0;
                case "SEED" -> match.contains() ? 0.6 : 0.9;
                default -> 0.0;
            };
            double sampleCoverage = dataRows == 0 ? 0.0
                    : Math.min(1.0, (double) stats.nonEmpty / Math.min(sampleLimit, dataRows));
            double confidence = clamp(0.45 * dictionaryMatch + 0.35 * stats.agreement
                    + 0.20 * sampleCoverage);
            String reason = !match.matched() ? "no-dictionary"
                    : (conflict ? "type-conflict" : match.source().toLowerCase(Locale.ROOT));
            boolean needsReview = confidence < props.getReviewConfidence()
                    || headerText == null || headerText.isBlank() || "MIXED".equals(inferredType);

            ColumnAnalysis column = new ColumnAnalysis(c,
                    match.canonical() == null ? normalized
                            : TableDictionaryProperties.normalize(match.canonical()),
                    inferredType,
                    BigDecimal.valueOf(confidence).setScale(3, RoundingMode.HALF_UP),
                    match.group(), BigDecimal.valueOf(match.matched() ? 0.5 : 0.0)
                            .setScale(3, RoundingMode.HALF_UP),
                    match.source(), reason, needsReview, alignOf(block, c));

            // LLM 只对「无字典匹配」的 review 列做**建议**：不自动改 canonical/type/group，
            // 也不清 review（只有人工确认写 column_synonym 才生效，P2-1）。
            if (needsReview && props.getLlm().isEnabled()
                    && llmCalls < props.getLlm().getMaxColumnsPerRequest()
                    && headerText != null && !headerText.isBlank()
                    && "NONE".equals(match.source())) {
                ColumnDictionaryLlmClient.Suggestion suggestion =
                        suggest(headerText, stats.sampleTexts());
                if (suggestion != null) {
                    llmCalls++;
                    column = new ColumnAnalysis(c, column.normalizedName(),
                            column.inferredType(), column.typeConfidence(),
                            column.semanticGroup(), column.groupConfidence(),
                            "LLM", "llm-suggested", true, column.align());
                }
            }
            columns.add(column);
        }
        assignGroups(columns, block, overrides, dataRows);
        double median = median(columns);
        int usable = 0;
        int review = 0;
        for (ColumnAnalysis column : columns) {
            if (column.usable()) {
                usable++;
            } else {
                review++;
            }
        }
        if (llmCalls > 0) {
            log.info("event=column_dictionary_llm kbId={} tableIndex={} calls={}",
                    kbId, block.tableIndex(), llmCalls);
        }
        return new TableAnalysis(columns, median, usable, review);
    }

    /** 供持久化层使用：给定列号对应的结果（缺失时给安全默认）。 */
    public ColumnAnalysis columnAt(TableAnalysis analysis, int col) {
        for (ColumnAnalysis column : analysis.columns()) {
            if (column.colIndex() == col) {
                return column;
            }
        }
        return new ColumnAnalysis(col, "", "TEXT", BigDecimal.ZERO, null, BigDecimal.ZERO,
                "NONE", "no-column", true, null);
    }

    private record Match(String canonical, String type, String group, boolean contains,
                         String source, boolean matched) {
    }

    /** 覆盖 > 种子精确 > 覆盖包含 > 种子包含。 */
    private Match resolveMatch(String normalized, Map<String, KbOverride> overrides) {
        if (normalized.isEmpty()) {
            return new Match(null, null, null, false, "NONE", false);
        }
        KbOverride exact = overrides.get(normalized);
        if (exact != null) {
            return new Match(exact.canonical(), exact.type(), exact.group(), false,
                    "KB_OVERRIDE", true);
        }
        ColumnDictionary.Match seed = dictionary.matchExact(normalized);
        if (seed != null) {
            return new Match(seed.canonical(), seed.type(), seed.group(), false, "SEED", true);
        }
        for (Map.Entry<String, KbOverride> entry : overrides.entrySet()) {
            if (normalized.contains(entry.getKey())) {
                return new Match(entry.getValue().canonical(), entry.getValue().type(),
                        entry.getValue().group(), true, "KB_OVERRIDE", true);
            }
        }
        ColumnDictionary.Match contains = dictionary.matchContains(normalized);
        if (contains != null) {
            return new Match(contains.canonical(), contains.type(), contains.group(), true,
                    "SEED", true);
        }
        return new Match(null, null, null, false, "NONE", false);
    }

    private Map<String, KbOverride> loadOverrides(Long kbId) {
        Map<String, KbOverride> map = new LinkedHashMap<>();
        if (kbId == null) {
            return map;
        }
        try {
            java.util.List<Map<String, Object>> rows = jdbc.queryForList(
                    "SELECT synonym_norm, canonical_name, target_type, target_group"
                            + " FROM column_synonym WHERE kb_id = ? AND active = 1",
                    kbId);
            for (Map<String, Object> row : rows) {
                Object norm = row.get("synonym_norm");
                if (norm == null) {
                    continue;
                }
                map.put(String.valueOf(norm), new KbOverride(
                        stringOf(row.get("canonical_name")),
                        normalizeEnum(stringOf(row.get("target_type"))),
                        normalizeEnum(stringOf(row.get("target_group")))));
            }
        } catch (Exception e) {
            log.warn("event=column_dictionary kbId={} phase=override reason={}", kbId,
                    LogSafe.reason(LogSafe.TABLE_PERSIST_FAILED, e));
        }
        return map;
    }

    private static String normalizeEnum(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return value.strip().toUpperCase(Locale.ROOT);
    }

    private static String stringOf(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private static String headerOf(TableBlock block, int col) {
        if (block.columns() == null) {
            return null;
        }
        for (TableColumn column : block.columns()) {
            if (column.colIndex() == col) {
                return column.headerText();
            }
        }
        return null;
    }

    private static String alignOf(TableBlock block, int col) {
        if (block.columns() == null) {
            return null;
        }
        for (TableColumn column : block.columns()) {
            if (column.colIndex() == col) {
                return column.align();
            }
        }
        return null;
    }

    private static List<TableCell> samplesOf(TableBlock block, int col, int limit) {
        List<TableCell> samples = new ArrayList<>(limit);
        int headerRows = Math.min(block.headerRowCount(), block.rows().size());
        for (int r = headerRows; r < block.rows().size() && samples.size() < limit; r++) {
            for (TableCell cell : block.rows().get(r).cells()) {
                if (cell.colIndex() == col && cell.valueType() != TableCell.CellType.EMPTY
                        && cell.valueText() != null && !cell.valueText().isBlank()) {
                    samples.add(cell);
                    break;
                }
            }
        }
        return samples;
    }

    /** 样本统计：主类型/占比/一致性/冲突/脱敏样例。 */
    private record Stats(String dominant, double agreement, int nonEmpty, boolean conflict,
                         List<String> sampleTexts) {
    }

    private Stats stats(List<TableCell> samples, boolean piiColumn) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        LinkedHashSet<String> distinct = new LinkedHashSet<>();
        double[] numericValues = new double[]{0, 0};
        for (TableCell cell : samples) {
            String type = classify(cell);
            counts.merge(type, 1, Integer::sum);
            if (cell.valueText() != null) {
                distinct.add(cell.valueText().strip());
            }
        }
        int total = counts.values().stream().mapToInt(Integer::intValue).sum();
        String dominant = "EMPTY";
        int best = 0;
        for (Map.Entry<String, Integer> entry : counts.entrySet()) {
            if (entry.getValue() > best) {
                best = entry.getValue();
                dominant = entry.getKey();
            }
        }
        double agreement = total == 0 ? 0.0 : (double) best / total;
        boolean conflict = false;
        List<String> texts = new ArrayList<>();
        for (TableCell cell : samples) {
            if (texts.size() >= 3) {
                break;
            }
            String masked = ColumnSampleMasker.mask(cell.valueText(),
                    props.getLlm().getMaxSampleChars(), piiColumn);
            if (!masked.isEmpty() && !texts.contains(masked)) {
                texts.add(masked);
            }
        }
        // 日期优先于数字：DATE/DATETIME 占比达阈值时以日期为准
        if (counts.getOrDefault("DATETIME", 0) + counts.getOrDefault("DATE", 0) >= 1
                && (counts.getOrDefault("DATETIME", 0) + counts.getOrDefault("DATE", 0))
                >= agreement * total * 0.9) {
            dominant = counts.getOrDefault("DATETIME", 0) > 0 ? "DATETIME" : "DATE";
            best = Math.max(best, counts.getOrDefault("DATETIME", 0) + counts.getOrDefault("DATE",
                    0));
            agreement = total == 0 ? 0.0 : (double) best / total;
        }
        return new Stats(dominant, agreement, total, conflict, texts);
    }

    /** 单元格 → 类型（金额需货币格式/符号；布尔按集合；日期先于数字）。 */
    private static String classify(TableCell cell) {
        if (cell.valueType() == TableCell.CellType.MONEY) {
            return "MONEY";
        }
        if (cell.valueType() == TableCell.CellType.DATE
                || cell.valueType() == TableCell.CellType.DATETIME) {
            return cell.valueType().name();
        }
        if (cell.valueType() == TableCell.CellType.BOOL) {
            return "BOOL";
        }
        if (cell.valueType() == TableCell.CellType.NUMBER) {
            return "NUMBER";
        }
        String text = cell.valueText() == null ? "" : cell.valueText().strip();
        if (text.isEmpty()) {
            return "EMPTY";
        }
        if (BOOL_VALUES.contains(text.toLowerCase(Locale.ROOT))) {
            return "BOOL";
        }
        if (DATE_TEXT.matcher(text).matches()) {
            return text.contains(":") ? "DATETIME" : "DATE";
        }
        if (TIME_TEXT.matcher(text).matches()) {
            return "DATETIME";
        }
        if (MONEY_TEXT.matcher(text).matches()) {
            return "MONEY";
        }
        if (NUMBER_TEXT.matcher(text.replace(",", "")).matches()) {
            return "NUMBER";
        }
        return "TEXT";
    }

    /** 类型决策：hint 与样本一致 → hint；样本不足 → hint(0.6)；主占比 ≥0.8 → 主类型；0.6–0.8 → MIXED。 */
    private String inferType(Stats stats, Match match) {
        String hint = match.type();
        // P1-3：KB 覆盖的 target_type 强制生效；ID 类（学号/编号）即使样本全是数字也按 TEXT 处理
        if ("KB_OVERRIDE".equals(match.source()) && hint != null) {
            return hint;
        }
        if ("ID".equals(match.group()) && hint != null) {
            return hint;
        }
        if (stats.nonEmpty == 0) {
            return hint == null ? "EMPTY" : hint;
        }
        if (hint != null) {
            if (compatible(hint, stats.dominant)) {
                return hint;   // MONEY ↔ NUMBER、DATE ↔ DATETIME 是细化而非冲突
            }
            if (stats.agreement >= props.getTypeRatio()) {
                return "MIXED";
            }
            return stats.nonEmpty < 3 ? hint : "MIXED";
        }
        if (stats.agreement >= props.getTypeRatio()) {
            return stats.dominant;
        }
        if (stats.agreement >= 0.6) {
            return "MIXED";
        }
        return "TEXT";
    }

    /** 字典 hint 与样本主类型是否「同族」（不视为冲突）。 */
    private static boolean compatible(String hint, String dominant) {
        if (hint.equals(dominant)) {
            return true;
        }
        if ("MONEY".equals(hint) && "NUMBER".equals(dominant)) {
            return true;
        }
        if ("NUMBER".equals(hint) && "MONEY".equals(dominant)) {
            return true;
        }
        return ("DATE".equals(hint) && "DATETIME".equals(dominant))
                || ("DATETIME".equals(hint) && "DATE".equals(dominant));
    }

    /** 分组列：cardinality/重复度/header hint，最多 2 列、优先最左，measure 列不参与。 */
    private void assignGroups(List<ColumnAnalysis> columns, TableBlock block,
                              Map<String, KbOverride> overrides, int dataRows) {
        record Candidate(ColumnAnalysis column, double score) {
        }
        List<Candidate> candidates = new ArrayList<>();
        int headerRows = Math.min(block.headerRowCount(), block.rows().size());
        for (ColumnAnalysis column : columns) {
            if (isMeasure(column.inferredType())) {
                continue;
            }
            Set<String> distinct = new LinkedHashSet<>();
            Map<String, Integer> repeats = new LinkedHashMap<>();
            int nonEmpty = 0;
            for (int r = headerRows; r < block.rows().size(); r++) {
                for (TableCell cell : block.rows().get(r).cells()) {
                    if (cell.colIndex() != column.colIndex()
                            || cell.valueType() == TableCell.CellType.EMPTY
                            || cell.valueText() == null || cell.valueText().isBlank()) {
                        continue;
                    }
                    String value = cell.valueText().strip();
                    nonEmpty++;
                    distinct.add(value);
                    repeats.merge(value, 1, Integer::sum);
                    break;
                }
            }
            if (nonEmpty == 0) {
                continue;
            }
            double cardinality = (double) distinct.size() / nonEmpty;
            int topRepeat = repeats.values().stream().mapToInt(Integer::intValue).max()
                    .orElse(0);
            Match match = resolveMatch(column.normalizedName(), overrides);
            boolean dimHint = "DIM".equals(match.group());
            boolean candidate = (cardinality <= props.getGroupCardinalityMax() && nonEmpty >= 5
                    && distinct.size() >= 2) || (dimHint && cardinality <= 0.5);
            if (!candidate) {
                continue;
            }
            double score = clamp(0.5 * (1 - cardinality) + 0.3 * (dimHint ? 1 : 0)
                    + 0.2 * Math.min(1.0, (double) topRepeat / 3));
            if (score < props.getGroupConfidenceMin()) {
                continue;
            }
            candidates.add(new Candidate(column, score));
        }
        candidates.sort(Comparator.comparingDouble(Candidate::score).reversed()
                .thenComparingInt(c -> c.column().colIndex()));
        int assigned = 0;
        for (Candidate candidate : candidates) {
            if (assigned >= 2) {
                break;
            }
            ColumnAnalysis column = candidate.column();
            int idx = columns.indexOf(column);
            // P1-2：分组列语义必须是 DIM/ID/TIME（不是 MEASURE），优先用字典 hint 的组
            Match match = resolveMatch(column.normalizedName(), overrides);
            String group = isGroupSemantic(match.group()) ? match.group() : "DIM";
            columns.set(idx, new ColumnAnalysis(column.colIndex(), column.normalizedName(),
                    column.inferredType(), column.typeConfidence(), group,
                    BigDecimal.valueOf(candidate.score()).setScale(3, RoundingMode.HALF_UP),
                    column.dictionarySource(), column.dictionaryReason(), column.needsReview(),
                    column.align()));
            assigned++;
        }
    }

    private static boolean isGroupSemantic(String group) {
        return "DIM".equals(group) || "ID".equals(group) || "TIME".equals(group);
    }

    private static boolean isMeasure(String type) {
        return "MONEY".equals(type) || "NUMBER".equals(type) || "DATE".equals(type)
                || "DATETIME".equals(type);
    }

    /** LLM 兜底（默认关）：失败/超时/非法 JSON 一律返回 null，保持 NEEDS_REVIEW。 */
    private ColumnDictionaryLlmClient.Suggestion suggest(String headerText,
                                                         List<String> samples) {
        String provider = "deepseek";
        ColumnDictionaryLlmClient client = null;
        for (ColumnDictionaryLlmClient candidate : llmClients) {
            if (provider.equals(candidate.provider())) {
                client = candidate;
                break;
            }
        }
        if (client == null) {
            return null;
        }
        String key = sha256(headerText + "\u0000" + String.join("\u0001", samples));
        synchronized (llmCache) {
            ColumnDictionaryLlmClient.Suggestion cached = llmCache.get(key);
            if (cached != null) {
                return cached;
            }
        }
        try {
            ColumnDictionaryLlmClient.Suggestion suggestion =
                    client.suggest(headerText, samples);
            synchronized (llmCache) {
                llmCache.put(key, suggestion);
            }
            return suggestion;
        } catch (Exception e) {
            String code = e instanceof ColumnLlmException cle
                    ? cle.code() : LogSafe.reason(LogSafe.TABLE_EXTRACT_FAILED, e);
            log.warn("event=column_dictionary_llm phase=suggest reason={}", code);
            return null;
        }
    }

    private static String sha256(String text) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] bytes = digest.digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(bytes.length * 2);
            for (byte b : bytes) {
                hex.append(String.format("%02x", b));
            }
            return hex.toString();
        } catch (Exception e) {
            return Integer.toHexString(text.hashCode());
        }
    }

    private static double median(List<ColumnAnalysis> columns) {
        if (columns.isEmpty()) {
            return 0.0;
        }
        List<Double> values = new ArrayList<>(columns.size());
        for (ColumnAnalysis column : columns) {
            values.add(column.typeConfidence().doubleValue());
        }
        values.sort(Double::compareTo);
        int mid = values.size() / 2;
        return values.size() % 2 == 0 ? (values.get(mid - 1) + values.get(mid)) / 2.0
                : values.get(mid);
    }

    private static double clamp(double value) {
        return Math.max(0.0, Math.min(1.0, value));
    }
}