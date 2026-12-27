package com.example.ragagent.manage.admin.table;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.DateUtil;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.xssf.usermodel.XSSFCell;
import org.apache.poi.xssf.usermodel.XSSFCellStyle;
import org.apache.poi.xssf.usermodel.XSSFFont;
import org.apache.poi.xssf.usermodel.XSSFRow;
import org.apache.poi.xssf.usermodel.XSSFSheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.springframework.stereotype.Component;

/**
 * XLSX 表格提取（POI）：每个 sheet → 一个或多个 {@link TableBlock}。
 *
 * <p><b>安全/上限</b>：只接收 xlsx（xls/xlsm 一律 UNSUPPORTED，宏工作簿按 vbaProject 探测拒绝）；
 * 不按 {@code getLastRowNum} 预分配网格，只迭代真实存在的行；行/列/单元格/合并区域/时长
 * 全部受 {@link TableProperties} 约束；zip 防炸弹保持 POI 默认（本类不改全局阈值）。</p>
 *
 * <p><b>公式</b>：只读缓存值，绝不求值/联网；无缓存 → EMPTY + {@code FORMULA_NO_CACHE}，
 * {@code raw_text} 保留公式文本。日期用 1900/1904 自动换算 + {@code app.table.timezone}
 * 同时落 {@code value_date} 与 {@code value_epoch_ms}。隐藏行列默认跳过并记 warning。</p>
 */
@Component
public class XlsxTableExtractor implements TableExtractor {

    private static final Pattern NUMERIC = Pattern.compile("^-?\\d[\\d,]*(\\.\\d+)?$");
    private static final Pattern DATE_TEXT = Pattern.compile(
            "^\\d{4}[-/]\\d{1,2}([-/]\\d{1,2})?([ T]\\d{1,2}:\\d{2}(:\\d{2})?)?$");
    /** 金额格式标记。 */
    private static final Pattern MONEY_FORMAT = Pattern.compile("[¥$€£]|CNY|USD|元");
    /** 表头词（与 docx 同源的最小集合）。 */
    private static final List<String> HEADER_WORDS = List.of(
            "名称", "日期", "时间", "金额", "数量", "编号", "序号", "单价", "客户", "部门",
            "合计", "小计", "类型", "备注", "状态", "项目", "说明", "单位", "科目", "成绩",
            "分数", "班级", "姓名", "学号", "供应商", "节点", "标准", "阶段", "计划完成日");
    /** 空行切分阈值：连续这么多空行 → 新表。 */
    private static final int EMPTY_ROW_GAP = 2;
    /** 表格块最小规模。 */
    private static final int MIN_ROWS = 2;
    private static final int MIN_COLS = 2;

    private final TableProperties props;
    private final String version;

    public XlsxTableExtractor(TableProperties props) {
        this.props = props;
        this.version = buildVersion();
    }

    @Override
    public boolean supports(String ext) {
        return "xlsx".equals(ext);
    }

    @Override
    public String version() {
        return version;
    }

    private static String buildVersion() {
        try {
            String value = "poi-" + org.apache.poi.Version.getVersion() + "-xlsx-1";
            return value.length() <= 32 ? value : value.substring(0, 32);
        } catch (Throwable ignored) {
            return "xlsx-1";
        }
    }

    @Override
    public TableExtractionResult extract(InputStream in, TableExtractContext ctx) throws Exception {
        byte[] bytes = in.readAllBytes();
        if (hasMacros(bytes)) {
            return TableExtractionResult.unsupported(version);
        }
        List<TableBlock> tables = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        int totalCells = 0;
        int totalMerged = 0;
        boolean dropped = false;
        if (ctx.expired()) {
            throw new java.util.concurrent.TimeoutException("xlsx extract timeout");
        }
        try (Workbook workbook = WorkbookFactory.create(new ByteArrayInputStream(bytes))) {
            if (ctx.expired()) {
                throw new java.util.concurrent.TimeoutException("xlsx extract timeout");
            }
            if (!(workbook instanceof XSSFWorkbook)) {
                return TableExtractionResult.unsupported(version);
            }
            ZoneId zone = ZoneId.of(props.getTimezone());
            int tableIndex = 0;
            for (int s = 0; s < workbook.getNumberOfSheets(); s++) {
                if (ctx.expired()) {
                    throw new java.util.concurrent.TimeoutException("xlsx extract timeout");
                }
                Sheet sheet = workbook.getSheetAt(s);
                try {
                    SheetResult result = extractSheet((XSSFSheet) sheet, zone, tableIndex, ctx);
                    tables.addAll(result.blocks());
                    warnings.addAll(result.warnings());
                    dropped = dropped || result.dropped();
                    tableIndex += result.blocks().size();
                    for (TableBlock block : result.blocks()) {
                        totalCells += block.nonEmptyCellCount();
                        totalMerged += block.mergedCellCount();
                    }
                } catch (java.util.concurrent.TimeoutException e) {
                    throw e;   // 超时要让上层映射成 EXTRACT_TIMEOUT，不吞成 SHEET_FAILED
                } catch (Exception e) {
                    // 单 sheet 失败跳过（不拖垮整簿）
                    warnings.add("SHEET_FAILED");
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

    /** 宏工作簿（vbaProject.bin）→ 不支持：避免误开带宏文件。 */
    private static boolean hasMacros(byte[] bytes) {
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(bytes))) {
            ZipEntry entry;
            int guard = 0;
            while ((entry = zip.getNextEntry()) != null && guard++ < 4096) {
                if (entry.getName().toLowerCase(java.util.Locale.ROOT)
                        .endsWith("vbaproject.bin")) {
                    return true;
                }
                zip.closeEntry();
            }
        } catch (Exception ignored) {
            return false;
        }
        return false;
    }

    private record SheetResult(List<TableBlock> blocks, List<String> warnings, boolean dropped) {
    }

    /** 单 sheet：把可见行切成块 → 每块建网格 → 合并展开 → 表头/单元格。 */
    private SheetResult extractSheet(XSSFSheet sheet, ZoneId zone, int firstTableIndex,
                                     TableExtractContext ctx)
            throws java.util.concurrent.TimeoutException {
        List<TableBlock> blocks = new ArrayList<>();
        List<String> sheetWarnings = new ArrayList<>();
        boolean dropped = false;
        List<RowData> rows = new ArrayList<>();
        boolean hiddenRowSkipped = false;
        for (Row row : sheet) {
            if (row.getZeroHeight()) {
                hiddenRowSkipped = true;
                continue;
            }
            RowData data = readRow(sheet, row);
            if (!data.cells().isEmpty()) {
                rows.add(data);
            } else {
                rows.add(new RowData(row.getRowNum(), Map.of()));   // 空行参与切分
            }
        }
        if (hiddenRowSkipped) {
            sheetWarnings.add("HIDDEN_ROWS_SKIPPED");
        }
        if (rows.stream().allMatch(r -> r.cells().isEmpty())) {
            return new SheetResult(List.of(), sheetWarnings, false);   // 空 sheet 跳过
        }

        List<List<RowData>> chunks = new ArrayList<>();
        List<RowData> current = new ArrayList<>();
        String headerSignature = null;
        int lastNonEmptyRow = Integer.MIN_VALUE;
        for (RowData row : rows) {
            boolean empty = row.cells().isEmpty();
            if (!empty) {
                boolean gap = lastNonEmptyRow != Integer.MIN_VALUE
                        && row.rowIndex() - lastNonEmptyRow > EMPTY_ROW_GAP;
                boolean repeatedHeader = headerSignature != null
                        && headerSignature.equals(signature(row, headerSignatureCols(row)));
                if (!current.isEmpty() && (gap || repeatedHeader)) {
                    chunks.add(current);
                    current = new ArrayList<>();
                    headerSignature = null;
                }
                lastNonEmptyRow = row.rowIndex();
                if (headerSignature == null) {
                    headerSignature = signature(row, maxCol(row) + 1);
                }
                current.add(row);
            } else if (!current.isEmpty()) {
                current.add(row);
            }
        }
        if (!current.isEmpty()) {
            chunks.add(current);
        }

        int localIndex = 0;
        for (List<RowData> chunk : chunks) {
            List<RowData> dataRows = chunk.stream().filter(r -> !r.cells().isEmpty()).toList();
            if (dataRows.size() < MIN_ROWS) {
                dropped = true;
                sheetWarnings.add("BLOCK_TOO_SMALL");
                continue;
            }
            int cols = dataRows.stream().mapToInt(r -> maxCol(r) + 1).max().orElse(0);
            if (cols < MIN_COLS) {
                dropped = true;
                sheetWarnings.add("BLOCK_TOO_SMALL");
                continue;
            }
            int maxRows = Math.max(1, props.getMaxRowsPerTable());
            int maxCols = Math.max(1, props.getMaxColsPerTable());
            int maxCells = Math.max(1, props.getMaxCellsPerTable());
            int rowLimit = Math.min(dataRows.size(), maxRows);
            int colLimit = Math.min(cols, maxCols);
            boolean cellOverflow = false;
            List<TableRow> tableRows = new ArrayList<>();
            // P2-2：合并按**原始 rowIndex** 映射，空白行切块后不会错位
            Map<Long, MergedRegion> mergeByPos = mergedRegions(sheet, dataRows, colLimit,
                    maxCells, ctx, sheetWarnings);
            int nonEmpty = 0;
            int usedCells = 0;
            for (int r = 0; r < rowLimit; r++) {
                if (ctx.expired()) {
                    throw new IllegalStateException("xlsx extract timeout");
                }
                RowData row = dataRows.get(r);
                int originalRow = row.rowIndex();
                List<TableCell> cells = new ArrayList<>(colLimit);
                int rowNonEmpty = 0;
                for (int c = 0; c < colLimit; c++) {
                    CellData cell = row.cells().get(c);
                    MergedRegion region = mergeByPos.get(posKey(originalRow, c));
                    TableCell built;
                    if (cell == null && region == null) {
                        cells.add(TableCell.empty(r, c));
                        continue;
                    }
                    if (region != null && !region.isOrigin(r, c)) {
                        TableCell copy = region.copyCell(r, c);
                        cells.add(copy);
                        // 空 origin 的副本只是占位，不计非空（P2-2）
                        if (copy.valueType() != TableCell.CellType.EMPTY) {
                            rowNonEmpty++;
                            nonEmpty++;
                            usedCells++;
                        }
                        continue;
                    }
                    built = cell == null ? TableCell.empty(r, c)
                            : toCell(cell, r, c, zone, sheetWarnings);
                    if (region != null && region.isOrigin(r, c)) {
                        built = built.withPositionAndMerge(r, c, region.originRow(),
                                region.originCol(), region.rowSpan(), region.colSpan());
                    }
                    cells.add(built);
                    if (built.valueType() != TableCell.CellType.EMPTY) {
                        rowNonEmpty++;
                        nonEmpty++;
                        usedCells++;
                        if (usedCells > maxCells) {
                            cellOverflow = true;
                        }
                    }
                }
                tableRows.add(new TableRow(r, row.rowIndex() + 1, TableRow.RowType.DATA, cells,
                        rowNonEmpty, 0.5, List.of()));
                if (cellOverflow) {
                    rowLimit = r + 1;
                    break;
                }
            }
            if (cellOverflow) {
                dropped = true;
                sheetWarnings.add("TABLE_CELL_LIMIT");
            }
            if (dataRows.size() > maxRows) {
                dropped = true;
                sheetWarnings.add("ROW_LIMIT");
            }
            if (cols > maxCols) {
                dropped = true;
                sheetWarnings.add("COL_LIMIT");
            }
            int headerRows = detectHeader(dataRows, rowLimit, colLimit, mergeByPos);
            List<TableRow> typed = new ArrayList<>(tableRows.size());
            for (TableRow row : tableRows) {
                typed.add(new TableRow(row.rowIndex(), row.sourceRowNo(),
                        row.rowIndex() < headerRows ? TableRow.RowType.HEADER
                                : TableRow.RowType.DATA,
                        row.cells(), row.cellCount(), row.confidence(), row.warnings()));
            }
            List<TableColumn> columns = buildColumns(typed, headerRows, colLimit);
            String sheetName = sheet.getSheetName();
            String caption = localIndex == 0 ? sheetName : sheetName + "#" + (localIndex + 1);
            blocks.add(new TableBlock(firstTableIndex + localIndex, truncate(caption, 500),
                    TableBlock.SourceType.XLSX, truncate("sheet:" + sheetName, 255), sheetName,
                    null, headerRows, columns, typed, 0.5,
                    distinct(sheetWarnings), version));
            localIndex++;
        }
        return new SheetResult(blocks, distinct(sheetWarnings), dropped);
    }

    private RowData readRow(XSSFSheet sheet, Row row) {
        Map<Integer, CellData> cells = new LinkedHashMap<>();
        for (Cell cell : row) {
            if (cell.getColumnIndex() >= props.getMaxColsPerTable()) {
                continue;
            }
            if (!props.isIncludeHidden() && sheet.isColumnHidden(cell.getColumnIndex())) {
                continue;
            }
            CellData data = toCellData(cell);
            if (data != null) {
                cells.put(cell.getColumnIndex(), data);
            }
        }
        return new RowData(row.getRowNum(), cells);
    }

    /** 单元格 → 内部表示（公式取缓存值；日期保留 LocalDateTime + epoch）。 */
    record CellData(String text, String raw, TableCell.CellType type, BigDecimal num,
                            LocalDateTime date, Long epochMs, List<String> warnings) {
    }

    private CellData toCellData(Cell cell) {
        List<String> warnings = new ArrayList<>();
        if (cell.getCellType() == CellType.FORMULA) {
            String formula = cell.getCellFormula();
            // 「有没有缓存值」要看 <v> 是否存在：POI 对无 <v> 的公式格会默认给 0，
            // 只看 getCachedFormulaResultType() 会把「无缓存」误当真实 0（设计 §3.2）。
            boolean cachedPresent = cell instanceof XSSFCell xcell && xcell.getCTCell().isSetV();
            CellType cached = cell.getCachedFormulaResultType();
            if (!cachedPresent || cached == CellType.BLANK || cached == CellType._NONE) {
                warnings.add("FORMULA_NO_CACHE");
                return new CellData(null, formula, TableCell.CellType.EMPTY, null, null, null,
                        warnings);
            }
            CellData cachedData = switch (cached) {
                case NUMERIC -> numeric(cell, warnings);
                case STRING -> text(cell.getRichStringCellValue().getString(), warnings);
                case BOOLEAN -> bool(cell.getBooleanCellValue());
                case ERROR -> new CellData("#ERROR", formula, TableCell.CellType.ERROR,
                        null, null, null, warnings);
                default -> new CellData(null, formula, TableCell.CellType.EMPTY, null, null,
                        null, warnings);
            };
            return new CellData(cachedData.text(), formula, cachedData.type(), cachedData.num(),
                    cachedData.date(), cachedData.epochMs(), cachedData.warnings());
        }
        return switch (cell.getCellType()) {
            case NUMERIC -> numeric(cell, warnings);
            case STRING -> text(cell.getRichStringCellValue().getString(), warnings);
            case BOOLEAN -> bool(cell.getBooleanCellValue());
            case ERROR -> new CellData("#ERROR", null, TableCell.CellType.ERROR, null, null,
                    null, warnings);
            default -> null;
        };
    }

    private CellData numeric(Cell cell, List<String> warnings) {
        if (DateUtil.isCellDateFormatted(cell)) {
            LocalDateTime local = cell.getLocalDateTimeCellValue();
            long epoch = ZonedDateTime.of(local, ZoneId.of(props.getTimezone()))
                    .toInstant().toEpochMilli();
            boolean hasTime = local.toLocalTime().getHour() != 0
                    || local.toLocalTime().getMinute() != 0
                    || local.toLocalTime().getSecond() != 0;
            String text = hasTime ? local.toString().replace('T', ' ')
                    : local.toLocalDate().toString();
            return new CellData(text, null,
                    hasTime ? TableCell.CellType.DATETIME : TableCell.CellType.DATE,
                    null, local, epoch, warnings);
        }
        double value = cell.getNumericCellValue();
        String format = formatString(cell);
        boolean money = format != null && MONEY_FORMAT.matcher(format).find();
        BigDecimal num = BigDecimal.valueOf(value);
        String text = format == null ? plainNumber(num) : formattedNumber(num, format);
        return new CellData(text, null, money ? TableCell.CellType.MONEY
                : TableCell.CellType.NUMBER, num, null, null, warnings);
    }

    private static String formatString(Cell cell) {
        if (cell instanceof XSSFCell xcell) {
            XSSFCellStyle style = xcell.getCellStyle();
            return style == null ? null : style.getDataFormatString();
        }
        return null;
    }

    private static String plainNumber(BigDecimal value) {
        return value.stripTrailingZeros().toPlainString();
    }

    private static String formattedNumber(BigDecimal value, String format) {
        String digits = format.contains(".00") || format.contains("0.00") ? "%.2f" : "%s";
        return "%.2f".equals(digits) ? String.format(java.util.Locale.ROOT, digits, value)
                : plainNumber(value);
    }

    private CellData text(String raw, List<String> warnings) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String text = raw.replace("\r\n", "\n").replace('\r', '\n');
        if (text.indexOf('\n') >= 0) {
            text = text.replaceAll("\\n+", " ");
            warnings.add("CELL_NEWLINE");
        }
        text = text.strip();
        TableCell.CellType type = TableCell.CellType.TEXT;
        BigDecimal num = null;
        if (NUMERIC.matcher(text.replace(",", "")).matches()) {
            type = TableCell.CellType.NUMBER;
            num = new BigDecimal(text.replace(",", ""));
        } else if (DATE_TEXT.matcher(text).matches()) {
            type = TableCell.CellType.DATE;
        }
        int max = Math.max(1, props.getMaxCellChars());
        if (text.length() > max) {
            warnings.add("CELL_TRUNCATED");
            text = text.substring(0, max);
        }
        return new CellData(text, null, type, num, null, null, warnings);
    }

    private static CellData bool(boolean value) {
        return new CellData(value ? "TRUE" : "FALSE", null, TableCell.CellType.BOOL,
                BigDecimal.valueOf(value ? 1 : 0), null, null, List.of());
    }

    private static TableCell toCell(CellData data, int row, int col, ZoneId zone,
                                    List<String> sheetWarnings) {
        return new TableCell(row, col, null, null, data.text(), data.raw(), data.type(),
                data.num(), data.date(), data.epochMs(), false, -1, -1, 1, 1, 0.5,
                data.warnings());
    }

    record RowData(int rowIndex, Map<Integer, CellData> cells) {
    }

    private static int maxCol(RowData row) {
        return row.cells().isEmpty() ? -1 : row.cells().keySet().stream()
                .mapToInt(Integer::intValue).max().orElse(-1);
    }

    private static String signature(RowData row, int cols) {
        StringBuilder text = new StringBuilder();
        for (int c = 0; c < cols; c++) {
            CellData cell = row.cells().get(c);
            text.append(cell == null || cell.text() == null ? "" : cell.text().strip());
            text.append('\u0001');
        }
        return text.toString();
    }

    private static int headerSignatureCols(RowData row) {
        return maxCol(row) + 1;
    }

    /**
     * 合并区域：按**原始 rowIndex** 映射（P2-2）——空白行切块后，块内的 dataRows 下标与
     * sheet 行号不再相等，用下标会让合并错位/丢失。合并起点不在本块 → 不属于该表。
     *
     * <p><b>资源上限（安全审查 MEDIUM）</b>：单区域面积、**每表累计展开预算**（主防线）、
     * {@code map} 位置数三重封顶，任一超限即跳过并 warning {@code MERGE_TOO_LARGE}；
     * 填充循环内每 256 格检查 deadline（超时抛 {@link java.util.concurrent.TimeoutException}）。</p>
     */
    Map<Long, MergedRegion> mergedRegions(XSSFSheet sheet, List<RowData> dataRows,
                                          int colLimit, int maxCells,
                                          TableExtractContext ctx, List<String> warnings)
            throws java.util.concurrent.TimeoutException {
        return mergedRegions(sheet, dataRows, colLimit, maxCells,
                ctx == null ? () -> false : ctx::expired, warnings);
    }

    /** 可注入「是否已过期」判断的版本（单测用；生产走 ctx::expired）。 */
    Map<Long, MergedRegion> mergedRegions(XSSFSheet sheet, List<RowData> dataRows,
                                          int colLimit, int maxCells,
                                          java.util.function.BooleanSupplier expired,
                                          List<String> warnings)
            throws java.util.concurrent.TimeoutException {
        if (expired.getAsBoolean()) {
            throw new java.util.concurrent.TimeoutException("xlsx merge timeout");
        }
        Map<Long, MergedRegion> map = new HashMap<>();
        Map<Integer, Integer> logicalByOriginal = new HashMap<>();
        for (int i = 0; i < dataRows.size(); i++) {
            logicalByOriginal.put(dataRows.get(i).rowIndex(), i);
        }
        int lastOriginal = dataRows.get(dataRows.size() - 1).rowIndex();
        int budget = Math.max(0, props.getMaxMergedRegions());
        int used = 0;
        int expandedCells = 0;
        List<CellRangeAddress> addresses = sheet.getMergedRegions();
        if (expired.getAsBoolean()) {
            throw new java.util.concurrent.TimeoutException("xlsx merge timeout");
        }
        for (CellRangeAddress address : addresses) {
            if (expired.getAsBoolean()) {
                throw new java.util.concurrent.TimeoutException("xlsx merge timeout");
            }
            if (used >= budget) {
                warnings.add("MERGED_LIMIT");
                break;
            }
            int originOriginal = address.getFirstRow();
            Integer originLogical = logicalByOriginal.get(originOriginal);
            if (originLogical == null) {
                continue;   // 合并起点不在这块表内（可能在空白区/别的块）
            }
            int colStart = address.getFirstColumn();
            if (colStart < 0 || colStart >= colLimit) {
                continue;
            }
            int rowEnd = Math.min(address.getLastRow(), lastOriginal);
            int rows = rowEnd - originOriginal + 1;
            int cols = Math.min(address.getLastColumn(), colLimit - 1) - colStart + 1;
            if (rows <= 1 && cols <= 1) {
                continue;
            }
            if ((long) rows * cols > maxCells) {
                warnings.add("MERGE_TOO_LARGE");
                continue;
            }
            // 累计展开预算（主防线）：多个「接近上限」的合并区域也不能把 map/内存撑爆
            long cells = (long) rows * cols;
            if (expandedCells + cells > maxCells) {
                warnings.add("MERGE_TOO_LARGE");
                continue;
            }
            if ((long) map.size() + cells > maxCells) {
                warnings.add("MERGE_TOO_LARGE");
                continue;
            }
            CellData origin = dataRows.get(originLogical).cells().get(colStart);
            MergedRegion region = new MergedRegion(originLogical, colStart, rows, cols, origin);
            int filled = 0;
            for (int r = 0; r < rows; r++) {
                for (int c = 0; c < cols; c++) {
                    if ((++filled & 0xFF) == 0 && expired.getAsBoolean()) {
                        throw new java.util.concurrent.TimeoutException("xlsx merge timeout");
                    }
                    if (map.size() >= maxCells) {
                        warnings.add("MERGE_TOO_LARGE");
                        return map;   // 位置数硬上限：绝不超
                    }
                    map.put(posKey(originOriginal + r, colStart + c), region);
                }
            }
            expandedCells += filled;
            used++;
        }
        return map;
    }

    /** 位置键：行号在高位（列数 < 1024），避免大行号与列号碰撞。 */
    private static long posKey(int row, int col) {
        return ((long) row << 10) | col;
    }

    /** 合并区域（含 origin 值，用于把副本写到每个逻辑位置）。 */
    private record MergedRegion(int originRow, int originCol, int rowSpan, int colSpan,
                                CellData origin) {

        boolean isOrigin(int row, int col) {
            return row == originRow && col == originCol;
        }

        TableCell copyCell(int row, int col) {
            if (origin == null) {
                return TableCell.empty(row, col)
                        .withPositionAndMerge(row, col, originRow, originCol, rowSpan, colSpan);
            }
            return new TableCell(row, col, null, null, origin.text(), origin.raw(),
                    origin.type(), origin.num(), origin.date(), origin.epochMs(), true,
                    originRow, originCol, rowSpan, colSpan, 0.5, origin.warnings());
        }
    }

    /** 表头：只从块首行判；首行有合并（块内）时可扩展到 2–3 行；全数字首行 → 0。 */
    private int detectHeader(List<RowData> dataRows, int rowLimit, int colLimit,
                             Map<Long, MergedRegion> merges) {
        if (rowLimit < 2) {
            return 0;
        }
        if (!headerCandidate(dataRows.get(0), colLimit)) {
            return 0;
        }
        int headerRows = 1;
        int firstRow = dataRows.get(0).rowIndex();
        boolean merged = false;
        for (int c = 0; c < colLimit; c++) {
            if (merges.containsKey(posKey(firstRow, c))) {
                merged = true;
                break;
            }
        }
        if (!merged) {
            return headerRows;
        }
        int limit = Math.min(3, rowLimit - 1);
        for (int r = 1; r < limit; r++) {
            if (!headerCandidate(dataRows.get(r), colLimit)) {
                break;
            }
            headerRows++;
        }
        return headerRows;
    }

    private static boolean headerCandidate(RowData row, int cols) {
        int nonEmpty = 0;
        int nonNumeric = 0;
        int hits = 0;
        for (int c = 0; c < cols; c++) {
            CellData cell = row.cells().get(c);
            if (cell == null || cell.text() == null || cell.text().isBlank()) {
                continue;
            }
            nonEmpty++;
            if (cell.type() != TableCell.CellType.NUMBER && cell.type() != TableCell.CellType.MONEY
                    && cell.type() != TableCell.CellType.DATE
                    && cell.type() != TableCell.CellType.DATETIME) {
                nonNumeric++;
            }
            String text = cell.text().toLowerCase(java.util.Locale.ROOT);
            for (String word : HEADER_WORDS) {
                if (text.contains(word)) {
                    hits++;
                    break;
                }
            }
        }
        return nonEmpty >= 2 && nonNumeric * 2 >= nonEmpty && hits * 2 >= nonEmpty;
    }

    private static List<TableColumn> buildColumns(List<TableRow> rows, int headerRows, int cols) {
        List<TableColumn> columns = new ArrayList<>(cols);
        for (int c = 0; c < cols; c++) {
            String headerText = headerRows > 0 && !rows.isEmpty()
                    ? textAt(rows.get(0), c) : null;
            StringBuilder path = new StringBuilder();
            String previous = null;
            for (int r = 0; r < headerRows && r < rows.size(); r++) {
                String text = textAt(rows.get(r), c);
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

    private static String textAt(TableRow row, int col) {
        for (TableCell cell : row.cells()) {
            if (cell.colIndex() == col) {
                return cell.valueText();
            }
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