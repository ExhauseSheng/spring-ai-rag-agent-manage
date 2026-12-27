package com.example.ragagent.manage.admin.table;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.apache.tika.Tika;
import org.springframework.stereotype.Component;

/**
 * Markdown 管道表提取（GFM 风格）：表头行 + 分隔行 + ≥1 数据行。
 *
 * <p>规则（方案 §3.3）：尊重 {@code \|} 与反引号代码 span；行首/尾 {@code |} 可选；
 * 分隔行的 {@code :---}/{@code :---:}/{@code ---:} 决定对齐；{@code <br>} 保留为换行；
 * 代码围栏（``` / ~~~）内一律忽略；列数不齐补/截 + warning；分隔行列数与表头不一致即不是表。</p>
 *
 * <p>读文件用 Tika（与现有 md 段落解析同源，处理 BOM/编码），**不修改** 段落解析路径。</p>
 */
@Component
public class MarkdownTableExtractor implements TableExtractor {

    /** 版本号（稳定值，落 extractor_version）。 */
    static final String VERSION = "md-1";
    /** 分隔行单元格：:?-{3,}:? */
    private static final Pattern SEPARATOR_CELL = Pattern.compile("^:?-{3,}:?$");
    private static final Pattern HEADING = Pattern.compile("^ {0,3}#{1,6}\\s+(.*)$");
    private static final Pattern FENCE = Pattern.compile("^ {0,3}(```|~~~).*$");
    private static final Pattern BR = Pattern.compile("(?i)<br\\s*/?>");

    private final TableProperties props;
    private final Tika tika = new Tika();

    public MarkdownTableExtractor(TableProperties props) {
        this.props = props;
    }

    @Override
    public boolean supports(String ext) {
        return "md".equals(ext);
    }

    @Override
    public String version() {
        return VERSION;
    }

    @Override
    public TableExtractionResult extract(InputStream in, TableExtractContext ctx) throws Exception {
        String text = tika.parseToString(in);
        String[] lines = text.replace("\r\n", "\n").replace('\r', '\n').split("\n", -1);
        List<TableBlock> tables = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        int totalCells = 0;
        int totalMerged = 0;
        boolean dropped = false;
        boolean inFence = false;
        String headingChain = null;
        int index = 0;
        for (int i = 0; i < lines.length; i++) {
            if (ctx.expired()) {
                throw new IllegalStateException("markdown table extract timeout");
            }
            String line = lines[i];
            boolean fence = FENCE.matcher(line).matches();
            if (fence) {
                inFence = !inFence;
                continue;
            }
            if (inFence) {
                continue;
            }
            Matcher heading = HEADING.matcher(line);
            if (heading.matches()) {
                headingChain = heading.group(1).strip();
                continue;
            }
            if (!looksLikeRow(line) || i + 1 >= lines.length
                    || !isSeparatorRow(lines[i + 1])) {
                continue;
            }
            List<String> headerCells = splitRow(line);
            List<String> separatorCells = splitRow(lines[i + 1]);
            if (headerCells.size() != separatorCells.size()) {
                continue;   // 分隔行列数不一致 → 不是表
            }
            int j = i + 2;
            List<List<String>> dataRows = new ArrayList<>();
            List<Integer> dataLines = new ArrayList<>();
            while (j < lines.length && looksLikeRow(lines[j]) && !isSeparatorRow(lines[j])) {
                dataRows.add(splitRow(lines[j]));
                dataLines.add(j + 1);
                j++;
            }
            if (dataRows.isEmpty()) {
                continue;   // 只有表头没有数据 → 不是表
            }
            if (tables.size() >= Math.max(1, props.getMaxTablesPerDoc())) {
                warnings.add("TABLE_LIMIT");
                dropped = true;
                break;
            }
            TableBlock block = buildBlock(index, headerCells, separatorCells, dataRows,
                    dataLines, headingChain, i + 1);
            tables.add(block);
            totalCells += block.nonEmptyCellCount();
            totalMerged += block.mergedCellCount();
            if (block.warnings().contains("ROW_LIMIT") || block.warnings().contains("COL_LIMIT")) {
                dropped = true;
            }
            index++;
            i = j - 1;
        }
        TableExtractionResult.Status status = tables.isEmpty()
                ? (dropped ? TableExtractionResult.Status.PARTIAL : TableExtractionResult.Status.NONE)
                : (dropped ? TableExtractionResult.Status.PARTIAL : TableExtractionResult.Status.EXTRACTED);
        return new TableExtractionResult(tables, status, warnings, totalCells, totalMerged,
                VERSION);
    }

    private TableBlock buildBlock(int tableIndex, List<String> headerCells,
                                  List<String> separatorCells, List<List<String>> dataRows,
                                  List<Integer> dataLines, String headingChain, int sourceLine) {
        List<String> warnings = new ArrayList<>();
        int declaredCols = headerCells.size();
        int maxCols = Math.max(1, props.getMaxColsPerTable());
        int cols = Math.min(declaredCols, maxCols);
        if (declaredCols > maxCols) {
            warnings.add("COL_LIMIT");
        }
        int maxRows = Math.max(1, props.getMaxRowsPerTable());
        boolean rowLimited = dataRows.size() + 1 > maxRows;
        List<List<String>> rowsData = dataRows;
        if (rowLimited) {
            rowsData = dataRows.subList(0, Math.max(0, maxRows - 1));
            warnings.add("ROW_LIMIT");
        }

        List<TableColumn> columns = new ArrayList<>(cols);
        for (int c = 0; c < cols; c++) {
            String header = cell(headerCells, c);
            columns.add(new TableColumn(c, header, header, alignment(separatorCells, c)));
        }

        List<TableRow> rows = new ArrayList<>(rowsData.size() + 1);
        List<TableCell> headerCellsRow = new ArrayList<>(cols);
        int headerNonEmpty = 0;
        for (int c = 0; c < cols; c++) {
            String value = cell(headerCells, c);
            if (value != null && !value.isBlank()) {
                headerNonEmpty++;
            }
            headerCellsRow.add(TableCell.text(0, c, value, sourceLine, null));
        }
        rows.add(new TableRow(0, sourceLine, TableRow.RowType.HEADER, headerCellsRow,
                headerNonEmpty, 0.6, List.of()));
        for (int r = 0; r < rowsData.size(); r++) {
            List<String> raw = rowsData.get(r);
            List<TableCell> cells = new ArrayList<>(cols);
            int nonEmpty = 0;
            for (int c = 0; c < cols; c++) {
                String value = cell(raw, c);
                if (c >= raw.size() && declaredCols <= maxCols) {
                    warnings.add("COL_MISMATCH");
                }
                if (value != null && !value.isBlank()) {
                    nonEmpty++;
                }
                cells.add(value == null ? TableCell.empty(r + 1, c)
                        : TableCell.text(r + 1, c, value, dataLines.get(r), null));
            }
            if (raw.size() > cols) {
                warnings.add("COL_MISMATCH");
            }
            rows.add(new TableRow(r + 1, dataLines.get(r), TableRow.RowType.DATA, cells,
                    nonEmpty, 0.5, List.of()));
        }
        List<String> tableWarnings = new ArrayList<>(warnings);
        if (containsBr(headerCells) || rowsData.stream().anyMatch(MarkdownTableExtractor::containsBr)) {
            tableWarnings.add("HTML_BR");
        }
        String caption = headingChain == null || headingChain.isBlank()
                ? "表" + (tableIndex + 1) : truncate(headingChain, 500);
        return new TableBlock(tableIndex, caption, TableBlock.SourceType.MD,
                truncate(headingChain, 255), null, null, 1, columns, rows, 0.5,
                distinct(tableWarnings), VERSION);
    }

    /** 行内是否像表格行（含未转义管道）。 */
    private static boolean looksLikeRow(String line) {
        if (line == null || line.isBlank()) {
            return false;
        }
        return countUnescapedPipes(line) > 0;
    }

    private static int countUnescapedPipes(String line) {
        int count = 0;
        boolean escaped = false;
        for (int i = 0; i < line.length(); i++) {
            char ch = line.charAt(i);
            if (ch == '\\' && !escaped) {
                escaped = true;
                continue;
            }
            if (ch == '|' && !escaped) {
                count++;
            }
            escaped = false;
        }
        return count;
    }

    private static boolean isSeparatorRow(String line) {
        if (line == null || line.isBlank() || countUnescapedPipes(line) == 0) {
            return false;
        }
        List<String> cells = splitRow(line);
        if (cells.isEmpty()) {
            return false;
        }
        for (String cell : cells) {
            if (!SEPARATOR_CELL.matcher(cell.strip()).matches()) {
                return false;
            }
        }
        return true;
    }

    /**
     * 按未转义 {@code |} / 代码 span 外的 {@code |} 切分，去掉首尾可选管道；
     * 单元格内 {@code \|} 还原为 {@code |}、{@code <br>} 还原为换行。
     */
    static List<String> splitRow(String line) {
        List<String> cells = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean escaped = false;
        boolean inCode = false;
        int pipeCount = 0;
        for (int i = 0; i < line.length(); i++) {
            char ch = line.charAt(i);
            if (escaped) {
                if (ch == '|' || ch == '\\') {
                    current.append(ch);
                } else {
                    current.append('\\').append(ch);
                }
                escaped = false;
                continue;
            }
            if (ch == '\\') {
                escaped = true;
                continue;
            }
            if (ch == '`') {
                inCode = !inCode;
                current.append(ch);
                continue;
            }
            if (ch == '|' && !inCode) {
                pipeCount++;
                cells.add(current.toString());
                current.setLength(0);
                continue;
            }
            current.append(ch);
        }
        cells.add(current.toString());
        // 行首/尾可选管道 → 去掉切分出的首个/末尾空串
        if (pipeCount > 0 && line.stripLeading().startsWith("|")) {
            cells.remove(0);
        }
        if (pipeCount > 0 && line.stripTrailing().endsWith("|")) {
            cells.remove(cells.size() - 1);
        }
        return cells;
    }

    private static String cell(List<String> cells, int index) {
        if (index >= cells.size()) {
            return null;
        }
        String value = cells.get(index);
        if (value == null) {
            return null;
        }
        value = BR.matcher(value).replaceAll("\n");
        value = value.replace('\u00a0', ' ');
        value = value.strip();
        return value.isEmpty() ? null : value;
    }

    private static boolean containsBr(List<String> cells) {
        for (String cell : cells) {
            if (cell != null && BR.matcher(cell).find()) {
                return true;
            }
        }
        return false;
    }

    private static String alignment(List<String> separators, int index) {
        if (index >= separators.size()) {
            return null;
        }
        String cell = separators.get(index).strip();
        boolean left = cell.startsWith(":");
        boolean right = cell.endsWith(":");
        if (left && right) {
            return "CENTER";
        }
        if (right) {
            return "RIGHT";
        }
        if (left) {
            return "LEFT";
        }
        return null;
    }

    private static List<String> distinct(List<String> values) {
        return new ArrayList<>(new java.util.LinkedHashSet<>(values));
    }

    private static String truncate(String value, int max) {
        if (value == null) {
            return null;
        }
        String text = value.strip();
        return text.length() <= max ? text : text.substring(0, max);
    }
}