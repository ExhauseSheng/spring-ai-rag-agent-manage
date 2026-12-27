package com.example.ragagent.manage.admin.table;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import org.apache.poi.xwpf.usermodel.IBodyElement;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFRun;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.apache.poi.xwpf.usermodel.XWPFTableCell;
import org.apache.poi.xwpf.usermodel.XWPFTableRow;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTTcPr;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.STMerge;
import org.springframework.stereotype.Component;

/**
 * DOCX 表格提取（POI）：按 {@code getBodyElements()} 顺序遍历，只取 body 顶层表。
 *
 * <p><b>为什么不用 {@code getTables()} 走全文</b>：body 顺序能保留表前段落（caption）与标题链，
 * 且不改变现有 {@code DocumentStructureParser} 的段落路径（表是旁路，不进 fullText/chunks）。</p>
 *
 * <p>合并展开：以最大行列建逻辑网格，{@code gridSpan} 横向复制、{@code vMerge}
 * restart/continue 纵向复制；每个副本 {@code merged=true} 且带 origin/span，A6 无需回读原文件。
 * 越界/孤儿 continue 只记 warning 并退化为空，不抛异常；单表异常跳过、整档异常交给服务层 FAILED。</p>
 */
@Component
public class DocxTableExtractor implements TableExtractor {

    /** 表前回看元素数（caption）。 */
    private static final int CAPTION_LOOKBACK = 3;
    /** 表头最多行数。 */
    private static final int MAX_HEADER_ROWS = 3;
    /** 标题样式前缀（Heading N / 标题 N）。 */
    private static final Pattern HEADING_STYLE = Pattern.compile("(?i)^(heading\\s*\\d|标题\\s*\\d)$");
    /** 数字/日期粗判（用于"下一行是数据"的表头判据）。 */
    private static final Pattern NUMERIC_START =
            Pattern.compile("^[¥$€£]?\\s*-?\\d[\\d,\\.]*\\s*(%|元|万元)?$");
    private static final Pattern DATE_START = Pattern.compile(
            "^\\d{2,4}[-/年.]\\d{1,2}([-/月.]\\d{1,2})?.*$");
    /** 常见表头词（命中率 ≥50% 视为表头行）。 */
    private static final Set<String> HEADER_WORDS = Set.of(
            "名称", "日期", "时间", "金额", "数量", "编号", "序号", "单价", "客户", "部门",
            "合计", "小计", "类型", "备注", "状态", "项目", "说明", "单位", "税率",
            "节点", "标准", "阶段", "计划完成日", "开始", "结束", "负责人", "科目",
            "成绩", "分数", "班级", "姓名", "学号", "供应商", "规格", "型号", "工序",
            "name", "date", "amount", "qty", "quantity", "price", "total", "no", "id",
            "remark", "type", "status", "unit");
    /** 合计行首词。 */
    private static final List<String> TOTAL_WORDS = List.of("合计", "总计", "小计", "total");

    private final TableProperties props;
    private final String version;

    public DocxTableExtractor(TableProperties props) {
        this.props = props;
        this.version = buildVersion();
    }

    @Override
    public boolean supports(String ext) {
        return "docx".equals(ext);
    }

    @Override
    public String version() {
        return version;
    }

    private static String buildVersion() {
        try {
            String poi = org.apache.poi.Version.getVersion();
            String value = "poi-" + poi + "-docx-1";
            return value.length() <= 32 ? value : value.substring(0, 32);
        } catch (Throwable ignored) {
            return "docx-1";
        }
    }

    @Override
    public TableExtractionResult extract(InputStream in, TableExtractContext ctx) throws Exception {
        List<TableBlock> tables = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        int totalCells = 0;
        int totalMerged = 0;
        boolean dropped = false;
        try (XWPFDocument document = new XWPFDocument(in)) {
            List<IBodyElement> elements = document.getBodyElements();
            String headingChain = null;
            int tableIndex = 0;
            for (int i = 0; i < elements.size(); i++) {
                if (ctx.expired()) {
                    throw new java.util.concurrent.TimeoutException("table extract timeout");
                }
                IBodyElement element = elements.get(i);
                if (element instanceof XWPFParagraph paragraph) {
                    String text = paragraph.getText();
                    if (text != null && !text.isBlank() && isHeading(paragraph)) {
                        headingChain = text.strip();
                    }
                    continue;
                }
                if (!(element instanceof XWPFTable table)) {
                    continue;
                }
                if (tables.size() >= Math.max(1, props.getMaxTablesPerDoc())) {
                    warnings.add("TABLE_LIMIT");
                    dropped = true;
                    break;
                }
                try {
                    TableBlock block = buildBlock(tableIndex, table, elements, i, headingChain,
                            ctx);
                    if (block != null) {
                        tables.add(block);
                        totalCells += block.nonEmptyCellCount();
                        totalMerged += block.mergedCellCount();
                        if (block.warnings().contains("ROW_LIMIT")
                                || block.warnings().contains("COL_LIMIT")) {
                            dropped = true;
                        }
                        tableIndex++;
                    }
                } catch (Exception e) {
                    // 单表失败只跳过该表（POI 对畸形表/合并越界常抛）
                    warnings.add("TABLE_FAILED");
                    dropped = true;
                }
            }
        }
        TableExtractionResult.Status status;
        if (tables.isEmpty()) {
            status = dropped ? TableExtractionResult.Status.PARTIAL
                    : TableExtractionResult.Status.NONE;
        } else {
            status = dropped ? TableExtractionResult.Status.PARTIAL
                    : TableExtractionResult.Status.EXTRACTED;
        }
        return new TableExtractionResult(tables, status, warnings, totalCells, totalMerged,
                version);
    }

    private static boolean isHeading(XWPFParagraph paragraph) {
        String style = paragraph.getStyle();
        return style != null && HEADING_STYLE.matcher(style.strip()).matches();
    }

    /** 表前最近的非空段落（≤3 个 body 元素）；没有则 "表N"。 */
    private static String findCaption(List<IBodyElement> elements, int tablePosition) {
        for (int i = tablePosition - 1; i >= Math.max(0, tablePosition - CAPTION_LOOKBACK); i--) {
            if (elements.get(i) instanceof XWPFParagraph paragraph) {
                String text = paragraph.getText();
                if (text != null && !text.isBlank()) {
                    return truncate(text.strip(), 500);
                }
            }
        }
        return null;
    }

    private TableBlock buildBlock(int tableIndex, XWPFTable table, List<IBodyElement> elements,
                                  int position, String headingChain, TableExtractContext ctx) {
        List<XWPFTableRow> rawRows = table.getRows();
        if (rawRows == null || rawRows.isEmpty()) {
            return null;
        }
        List<String> warnings = new ArrayList<>();
        boolean nested = false;
        for (XWPFTableRow row : rawRows) {
            for (XWPFTableCell cell : row.getTableCells()) {
                for (IBodyElement child : cell.getBodyElements()) {
                    if (child instanceof XWPFTable) {
                        nested = true;
                    }
                }
            }
        }
        if (nested) {
            warnings.add("NESTED_TABLE_IGNORED");
        }

        int maxRows = Math.max(1, props.getMaxRowsPerTable());
        int maxCols = Math.max(1, props.getMaxColsPerTable());
        int rowsToRead = Math.min(rawRows.size(), maxRows);
        if (rawRows.size() > maxRows) {
            warnings.add("ROW_LIMIT");
        }

        // ① 原始网格：横向 gridSpan 展开，纵向 vMerge 用 origin 表暂存
        List<Map<Integer, TableCell>> grid = new ArrayList<>(rowsToRead);
        List<Set<Integer>> boldCols = new ArrayList<>(rowsToRead);
        Map<Integer, TableCell> verticalOrigins = new HashMap<>();
        Map<Integer, Integer> verticalSpans = new HashMap<>();
        int observedCols = 0;
        for (int r = 0; r < rowsToRead; r++) {
            if (ctx.expired()) {
                throw new IllegalStateException("table extract timeout");
            }
            Map<Integer, TableCell> row = new LinkedHashMap<>();
            Set<Integer> boldInRow = new java.util.HashSet<>();
            int col = 0;
            for (XWPFTableCell cell : rawRows.get(r).getTableCells()) {
                if (col >= maxCols) {
                    warnings.add("COL_LIMIT");
                    break;
                }
                if (isBold(cell)) {
                    boldInRow.add(col);
                }
                int span = gridSpan(cell);
                String text = normalizeCellText(cellText(cell), warnings);
                STMerge.Enum merge = vMerge(cell);
                Integer sourceRowNo = r + 1;
                if (merge == STMerge.CONTINUE) {
                    TableCell origin = verticalOrigins.get(col);
                    if (origin == null) {
                        warnings.add("MERGE_CONFLICT");
                        put(row, TableCell.empty(r, col), col, span, maxCols);
                    } else {
                        TableCell copy = origin.copyToRow(r, sourceRowNo);
                        put(row, copy, col, span, maxCols);
                        verticalSpans.merge(col, 1, Integer::sum);
                    }
                } else {
                    TableCell base = text == null ? TableCell.empty(r, col)
                            : TableCell.text(r, col, text, sourceRowNo, null);
                    if (merge == STMerge.RESTART) {
                        verticalOrigins.put(col, base);
                        verticalSpans.put(col, 1);
                        put(row, base, col, span, maxCols);
                    } else if (span > 1) {
                        put(row, base, col, span, maxCols);
                    } else {
                        row.put(col, base);
                    }
                }
                col += span;
            }
            observedCols = Math.max(observedCols, col);
            grid.add(row);
            boldCols.add(boldInRow);
        }

        // ② 纵向合并的 span 回填（origin 与所有副本）
        for (Map.Entry<Integer, TableCell> entry : verticalOrigins.entrySet()) {
            int colIndex = entry.getKey();
            int rowSpan = verticalSpans.getOrDefault(colIndex, 1);
            int originRow = entry.getValue().rowIndex();
            for (Map<Integer, TableCell> row : grid) {
                TableCell cell = row.get(colIndex);
                if (cell == null) {
                    continue;
                }
                int cellRow = cell.rowIndex();
                if (cellRow < originRow || cellRow >= originRow + rowSpan) {
                    continue;
                }
                if (cellRow == originRow || cell.merged()) {
                    row.put(colIndex, cell.withPositionAndMerge(cellRow, colIndex, originRow,
                            colIndex, rowSpan, Math.max(1, cell.mergeColSpan())));
                }
            }
        }

        // ③ 行对象 + 表头判定
        int headerRows = detectHeaderRows(grid, boldCols, observedCols);
        List<TableRow> rows = new ArrayList<>(grid.size());
        int nonEmpty = 0;
        for (int r = 0; r < grid.size(); r++) {
            Map<Integer, TableCell> rawRow = grid.get(r);
            List<TableCell> cells = new ArrayList<>(observedCols);
            int rowNonEmpty = 0;
            for (int c = 0; c < observedCols; c++) {
                TableCell cell = rawRow.get(c);
                if (cell == null) {
                    cells.add(TableCell.empty(r, c));
                } else {
                    cells.add(cell);
                    if (cell.valueType() != TableCell.CellType.EMPTY) {
                        rowNonEmpty++;
                        nonEmpty++;
                    }
                }
            }
            TableRow.RowType type = r < headerRows ? TableRow.RowType.HEADER
                    : rowType(rawRow);
            rows.add(new TableRow(r, r + 1, type, cells, rowNonEmpty, 0.5, List.of()));
        }

        List<TableColumn> columns = buildColumns(grid, headerRows, observedCols);
        String caption = findCaption(elements, position);
        String sourceRef = headingChain == null || headingChain.isBlank()
                ? caption : headingChain;
        if (caption == null) {
            caption = "表" + (tableIndex + 1);
        }
        return new TableBlock(tableIndex, caption, TableBlock.SourceType.DOCX,
                truncate(sourceRef, 255), null, null, headerRows, columns, rows,
                0.5, warnings, version);
    }

    /**
     * 把 base 铺到本行的 col..col+span-1（H1）：每个逻辑位置都是**独立位置**的副本，
     * origin 只记在 merge_origin_*；否则一行里会出现重复 colIndex，落库触发 uk_row_col。
     */
    private void put(Map<Integer, TableCell> row, TableCell base, int col, int span,
                     int maxCols) {
        int originRow = base.merged() ? base.mergeOriginRow() : base.rowIndex();
        int originCol = base.merged() ? base.mergeOriginCol() : col;
        int rowSpan = Math.max(1, base.mergeRowSpan());
        int actualSpan = Math.max(1, Math.min(span, maxCols - col));
        for (int k = 0; k < actualSpan; k++) {
            row.put(col + k, base.withPositionAndMerge(base.rowIndex(), col + k,
                    originRow, originCol, rowSpan, actualSpan));
        }
    }

    private static TableRow.RowType rowType(Map<Integer, TableCell> row) {
        for (TableCell cell : row.values()) {
            if (cell.valueText() == null) {
                continue;
            }
            String text = cell.valueText().strip().toLowerCase(java.util.Locale.ROOT);
            for (String word : TOTAL_WORDS) {
                if (text.startsWith(word)) {
                    return TableRow.RowType.TOTAL;
                }
            }
            break;
        }
        return TableRow.RowType.DATA;
    }

    private static List<TableColumn> buildColumns(List<Map<Integer, TableCell>> grid,
                                                  int headerRows, int cols) {
        List<TableColumn> columns = new ArrayList<>(cols);
        for (int c = 0; c < cols; c++) {
            String headerText = headerRows > 0 ? textAt(grid, 0, c) : null;
            StringBuilder path = new StringBuilder();
            String previous = null;
            for (int r = 0; r < headerRows; r++) {
                String text = textAt(grid, r, c);
                if (text == null || text.isBlank() || text.equals(previous)) {
                    continue;
                }
                if (path.length() > 0) {
                    path.append(" / ");
                }
                path.append(text.strip());
                previous = text;
            }
            columns.add(new TableColumn(c, truncate(headerText, 500),
                    truncate(path.length() == 0 ? null : path.toString(), 1000), null));
        }
        return columns;
    }

    private static String textAt(List<Map<Integer, TableCell>> grid, int row, int col) {
        if (row >= grid.size()) {
            return null;
        }
        TableCell cell = grid.get(row).get(col);
        return cell == null ? null : cell.valueText();
    }

    /**
     * 表头行判定（H2 第一版，保守）：**只从首行开始**，且没有强多行信号时最多 1 行。
     *
     * <p>旧规则「下一行首列是数字 → 本行是表头」在连续判定下会沿流水号一路向上吞数据行
     * （settlement 4 行被判 3 行表头、bigtable 吞 2 行）。现在的判据：
     * 候选表头必须「≥2 个单元格、≥50% 非数字文本」，再满足其一（表头词命中 / 本行有合并 /
     * 粗体 / 下一行有数字）；多行表头只在首行有合并或下一行同列留空这类强信号下扩展。</p>
     */
    private int detectHeaderRows(List<Map<Integer, TableCell>> grid,
                                 List<Set<Integer>> boldCols, int cols) {
        if (grid.isEmpty() || grid.size() < 2) {
            return 0;   // 只有一行：宁可无表头，也不把唯一数据行当表头
        }
        if (!looksLikeHeader(grid, boldCols, 0, cols)) {
            return 0;
        }
        int headerRows = 1;
        boolean strongMultiRow = rowHasMerged(grid.get(0), cols)
                || nextRowBlankUnderText(grid, 0, cols);
        if (!strongMultiRow) {
            return headerRows;
        }
        int limit = Math.min(MAX_HEADER_ROWS, grid.size() - 1);   // 至少留 1 行数据
        for (int r = 1; r < limit; r++) {
            if (!looksLikeHeader(grid, boldCols, r, cols)) {
                break;
            }
            headerRows++;
        }
        return headerRows;
    }

    /**
     * 候选表头行：≥2 个非空单元格、≥50% 非数字文本，并且命中任一表头信号。
     * **NUMERIC_START 不能单独成立**（H2）：全数字行只能是数据。
     */
    private static boolean looksLikeHeader(List<Map<Integer, TableCell>> grid,
                                           List<Set<Integer>> boldCols, int row, int cols) {
        int nonEmpty = 0;
        int nonNumeric = 0;
        int hits = 0;
        for (int c = 0; c < cols; c++) {
            TableCell cell = grid.get(row).get(c);
            if (cell == null || cell.valueText() == null || cell.valueText().isBlank()) {
                continue;
            }
            nonEmpty++;
            String text = cell.valueText().strip();
            if (!isNumericOrDate(text)) {
                nonNumeric++;
            }
            if (matchesHeaderWord(text)) {
                hits++;
            }
        }
        if (nonEmpty < 2 || nonNumeric * 2 < nonEmpty) {
            return false;
        }
        if (hits * 2 >= nonEmpty) {
            return true;
        }
        // R1：合并只在「首行」或「本行有空缺（纯标题行）」时才算表头信号。
        // 数据行的 vMerge 是分组展示（同一客户多行明细），整行填满时绝不能当表头。
        if (rowHasMerged(grid.get(row), cols) && (row == 0 || nonEmpty < cols)) {
            return true;
        }
        if (row < boldCols.size() && !boldCols.get(row).isEmpty()) {
            return true;
        }
        return nextRowHasNumeric(grid, row + 1, cols);
    }

    /** 本行是否有合并单元格（强多行表头信号）。 */
    private static boolean rowHasMerged(Map<Integer, TableCell> row, int cols) {
        for (int c = 0; c < cols; c++) {
            TableCell cell = row.get(c);
            if (cell != null && cell.merged()) {
                return true;
            }
        }
        return false;
    }

    /** 下一行在「本行有文字」的列上留空（典型的第二行表头形态）。 */
    private static boolean nextRowBlankUnderText(List<Map<Integer, TableCell>> grid, int row,
                                                 int cols) {
        if (row + 1 >= grid.size()) {
            return false;
        }
        Map<Integer, TableCell> current = grid.get(row);
        Map<Integer, TableCell> next = grid.get(row + 1);
        for (int c = 0; c < cols; c++) {
            TableCell cell = current.get(c);
            String text = cell == null ? null : cell.valueText();
            if (text == null || text.isBlank()) {
                continue;
            }
            TableCell below = next.get(c);
            if (below == null || below.valueText() == null || below.valueText().isBlank()) {
                return true;
            }
        }
        return false;
    }

    /** 下一行是否存在数字/日期单元格（表头下的数据行特征）。 */
    private static boolean nextRowHasNumeric(List<Map<Integer, TableCell>> grid, int row,
                                             int cols) {
        if (row >= grid.size()) {
            return false;
        }
        int numeric = 0;
        int nonEmpty = 0;
        for (int c = 0; c < cols; c++) {
            TableCell cell = grid.get(row).get(c);
            if (cell == null || cell.valueText() == null || cell.valueText().isBlank()) {
                continue;
            }
            nonEmpty++;
            if (isNumericOrDate(cell.valueText().strip())) {
                numeric++;
            }
        }
        return nonEmpty > 0 && numeric * 2 >= nonEmpty;
    }

    private static boolean isNumericOrDate(String text) {
        return NUMERIC_START.matcher(text).matches() || DATE_START.matcher(text).matches();
    }

    private static boolean matchesHeaderWord(String text) {
        String lower = text.strip().toLowerCase(java.util.Locale.ROOT);
        for (String word : HEADER_WORDS) {
            if (lower.contains(word)) {
                return true;
            }
        }
        return false;
    }

    /** 单元格文本：POI 的 {@code getText()} 不插段落分隔，这里按段落拼 {@code \n}（触发换行归一与告警）。 */
    private static String cellText(XWPFTableCell cell) {
        StringBuilder text = new StringBuilder();
        for (var paragraph : cell.getParagraphs()) {
            String value = paragraph.getText();
            if (value != null && !value.isEmpty()) {
                if (text.length() > 0) {
                    text.append('\n');
                }
                text.append(value);
            }
        }
        return text.length() == 0 ? null : text.toString();
    }

    /** 单元格里是否有粗体 run（Word 表头常靠粗体）。 */
    private static boolean isBold(XWPFTableCell cell) {
        for (var paragraph : cell.getParagraphs()) {
            for (XWPFRun run : paragraph.getRuns()) {
                if (run.isBold()) {
                    return true;
                }
            }
        }
        return false;
    }

    private static int gridSpan(XWPFTableCell cell) {
        CTTcPr tcPr = cell.getCTTc().getTcPr();
        if (tcPr != null && tcPr.isSetGridSpan() && tcPr.getGridSpan().getVal() != null) {
            try {
                return Math.max(1, tcPr.getGridSpan().getVal().intValue());
            } catch (Exception ignored) {
                return 1;
            }
        }
        return 1;
    }

    private static STMerge.Enum vMerge(XWPFTableCell cell) {
        CTTcPr tcPr = cell.getCTTc().getTcPr();
        if (tcPr == null || !tcPr.isSetVMerge()) {
            return null;
        }
        var merge = tcPr.getVMerge();
        if (merge == null || merge.getVal() == null) {
            return STMerge.CONTINUE;   // <w:vMerge/> 无 val 即 continue
        }
        return STMerge.RESTART.equals(merge.getVal()) ? STMerge.RESTART : STMerge.CONTINUE;
    }

    /** 单元格换行归一（\n/\r → 空格）并截断到 max-cell-chars。 */
    private String normalizeCellText(String raw, List<String> warnings) {
        if (raw == null) {
            return null;
        }
        String text = raw.replace("\r\n", "\n").replace('\r', '\n');
        if (text.indexOf('\n') >= 0) {
            text = text.replaceAll("\\n+", " ");
            warnings.add("CELL_NEWLINE");
        }
        text = text.replace('\u00a0', ' ');
        text = text.strip();
        if (text.isEmpty()) {
            return null;
        }
        int max = Math.max(1, props.getMaxCellChars());
        if (text.length() > max) {
            warnings.add("CELL_TRUNCATED");
            return text.substring(0, max);
        }
        return text;
    }

    private static String truncate(String value, int max) {
        if (value == null) {
            return null;
        }
        String text = value.strip();
        if (text.isEmpty()) {
            return null;
        }
        return text.length() <= max ? text : text.substring(0, max);
    }

    /** 供测试：把一段文本粗判成数字/日期（与表头判据同源）。 */
    static boolean looksNumericOrDate(String value) {
        if (value == null) {
            return false;
        }
        String text = value.strip();
        return NUMERIC_START.matcher(text).matches() || DATE_START.matcher(text).matches();
    }
}