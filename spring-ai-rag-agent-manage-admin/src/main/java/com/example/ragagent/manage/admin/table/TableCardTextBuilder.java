package com.example.ragagent.manage.admin.table;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import org.springframework.stereotype.Service;

import com.example.ragagent.manage.admin.table.TableCardRepository.StoredColumn;
import com.example.ragagent.manage.admin.table.TableCardRepository.StoredTable;

/**
 * A6 卡片文本构建（纯函数，不读库、不联网）。
 *
 * <p>格式 §1.1；§8 复审口径：**列名进卡（含姓名/学号），只有样例值按 PII 规则过滤**；
 * 卡片上限 1600 字/40 列/每列 3 个 ≤24 字样例，按列边界截断。</p>
 */
@Service
public class TableCardTextBuilder {

    /** 卡片模板版本前缀（进 card_version）。 */
    static final String TEMPLATE = "表卡片v1";

    private final TableCardsProperties props;

    public TableCardTextBuilder(TableCardsProperties props) {
        this.props = props;
    }

    /** 构建结果：文本 + 版本哈希 + 可用列数。 */
    public record CardText(String text, String cardVersion, int usableColumns,
                           List<String> warnings) {
    }

    /**
     * @param table   表元数据（status 必须是 EXTRACTED/PARTIAL；调用方已过滤）
     * @param columns 列（含 review 列，review 列只标“待确认”且不带样例）
     * @param samples 允许列的样例值（column → values，已由仓库按需取）
     */
    public CardText build(StoredTable table, List<StoredColumn> columns,
                          Map<Integer, List<String>> samples) {
        String caption = CardPiiFilter.maskCaption(table.caption(),
                props.getMaxCaptionChars());
        if (caption == null) {
            caption = "[已脱敏表]";
        }
        int maxCols = Math.max(1, props.getMaxCardColumns());
        List<StoredColumn> usable = new ArrayList<>();
        List<StoredColumn> review = new ArrayList<>();
        for (StoredColumn column : columns) {
            if ("EMPTY".equalsIgnoreCase(column.inferredType())) {
                continue;
            }
            if (column.needsReview()) {
                review.add(column);
            } else {
                usable.add(column);
            }
        }
        if (usable.isEmpty()) {
            return new CardText("", "", 0, List.of());   // 0 可用列不产卡
        }
        List<String> cardWarnings = new ArrayList<>();
        int maxChars = Math.max(64, props.getMaxCardChars());
        StringBuilder text = new StringBuilder(512);
        text.append(TEMPLATE).append('\n');
        text.append("标题：").append(caption).append('\n');

        List<StoredColumn> selected = new ArrayList<>(usable);
        for (StoredColumn column : review) {
            if (selected.size() >= maxCols) {
                break;
            }
            selected.add(column);
        }
        if (selected.size() > maxCols) {
            selected = selected.subList(0, maxCols);
        }
        if (usable.size() > maxCols) {
            cardWarnings.add("COLUMN_TRUNCATED");
        }
        StringBuilder columnLine = new StringBuilder("列：");
        for (StoredColumn column : selected) {
            String piece = columnName(column) + (column.needsReview() ? "|待确认" : "") + "；";
            if (columnLine.length() + piece.length() > maxChars / 2) {
                break;
            }
            columnLine.append(piece);
        }
        text.append(columnLine).append('\n');

        StringBuilder sampleLine = new StringBuilder("示例：");
        boolean first = true;
        // P2-3：样例只来自**入选列**（≤ max-card-columns），列被截断的列不再回填样例
        for (StoredColumn column : selected) {
            if (column.needsReview()) {
                continue;
            }
            if (!CardPiiFilter.sampleAllowed(column.headerText(), column.normalizedName(),
                    column.inferredType(), column.semanticGroup(), column.needsReview())) {
                continue;   // 纵深防御：即使调用方传了不允许列的样例，也绝不写进卡片
            }
            List<String> values = samples.getOrDefault(column.colIndex(), List.of());
            if (values.isEmpty()) {
                continue;
            }
            for (String value : values) {
                if (value == null || value.isBlank()) {
                    continue;
                }
                String masked = CardPiiFilter.maskSample(value, props.getMaxSampleChars());
                String piece = (first ? "" : "；") + shortName(column) + "=" + masked;
                if (text.length() + sampleLine.length() + piece.length() > maxChars) {
                    break;
                }
                sampleLine.append(piece);
                first = false;
            }
        }
        if (!first) {
            text.append(sampleLine).append('\n');
        }
        text.append("行数：").append(table.dataRowCount()).append('\n');
        String source = table.sourceRef() == null || table.sourceRef().isBlank()
                ? table.sheetName() : table.sourceRef();
        if (source != null && !source.isBlank()) {
            text.append("来源：").append(truncate(source, 120)).append('\n');
        }
        String cardText = text.toString();
        if (cardText.length() > maxChars) {
            cardText = truncateAtColumnBoundary(cardText, maxChars);
        }
        String version = "v" + props.getTemplateVersion() + ":"
                + sha256(props.getTemplateVersion() + "|" + table.schemaVersion() + "|"
                + cardText).substring(0, 32);
        return new CardText(cardText, version, usable.size(), List.copyOf(cardWarnings));
    }

    /** 列名：header|normalized|type|group（各段截断 40 字）。 */
    private static String columnName(StoredColumn column) {
        return truncate(nullToEmpty(column.headerText()), 40) + "|"
                + truncate(nullToEmpty(column.normalizedName()), 40) + "|"
                + nullToEmpty(column.inferredType()) + "|" + nullToEmpty(column.semanticGroup());
    }

    /** 示例行里用表头短名（截断 24）。 */
    private static String shortName(StoredColumn column) {
        String header = column.headerText() == null || column.headerText().isBlank()
                ? column.normalizedName() : column.headerText();
        return truncate(nullToEmpty(header), 24);
    }

    /** 按列边界（分号/换行）截断，避免切半列或代理对。 */
    static String truncateAtColumnBoundary(String text, int maxChars) {
        if (text.length() <= maxChars) {
            return text;
        }
        int cut = Math.max(1, maxChars - 1);   // 预留省略号，最终长度仍 ≤ maxChars
        int boundary = Math.max(text.lastIndexOf('；', cut), text.lastIndexOf('\n', cut));
        if (boundary > maxChars / 2) {
            cut = boundary + 1;
        }
        if (cut > 0 && Character.isHighSurrogate(text.charAt(cut - 1))) {
            cut--;
        }
        return text.substring(0, cut) + "…";
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    private static String truncate(String value, int max) {
        String text = value == null ? "" : value.strip();
        if (text.length() <= max) {
            return text;
        }
        int cut = max;
        if (Character.isHighSurrogate(text.charAt(cut - 1))) {
            cut--;
        }
        return text.substring(0, cut);
    }

    private static String sha256(String text) {
        try {
            var digest = java.security.MessageDigest.getInstance("SHA-256");
            byte[] bytes = digest.digest(text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(bytes.length * 2);
            for (byte b : bytes) {
                hex.append(String.format("%02x", b));
            }
            return hex.toString();
        } catch (Exception e) {
            return Integer.toHexString(text.hashCode());
        }
    }

    /** 供测试/排查：判断某列是否允许样例（透传 PII 规则）。 */
    static boolean sampleAllowed(StoredColumn column) {
        return CardPiiFilter.sampleAllowed(column.headerText(), column.normalizedName(),
                column.inferredType(), column.semanticGroup(), column.needsReview());
    }

    /** 供测试/排查：卡片里允许出现的列（去重保序）。 */
    static Set<Integer> sampleColumns(List<StoredColumn> columns) {
        Set<Integer> out = new LinkedHashSet<>();
        for (StoredColumn column : columns) {
            if (sampleAllowed(column)) {
                out.add(column.colIndex());
            }
        }
        return out;
    }

    /** 供测试/排查：按列号索引（保持顺序）。 */
    static Map<Integer, StoredColumn> byIndex(List<StoredColumn> columns) {
        Map<Integer, StoredColumn> map = new LinkedHashMap<>();
        for (StoredColumn column : columns) {
            map.putIfAbsent(column.colIndex(), column);
        }
        return map;
    }
}