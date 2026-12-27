package com.example.ragagent.manage.admin.table;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.ss.usermodel.CreationHelper;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.xssf.usermodel.XSSFCell;
import org.apache.poi.xssf.usermodel.XSSFRow;
import org.apache.poi.xssf.usermodel.XSSFSheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;

/**
 * A3 xlsx 提取：多 sheet / 合并 / 公式缓存与无缓存 / 1900-1904 日期 / 金额 / 隐藏行列 /
 * 同 sheet 两表 / 空 sheet / 超限与恶意 dimension。
 */
class XlsxTableExtractorTest {

    private final TableProperties props = new TableProperties();
    private final XlsxTableExtractor extractor = new XlsxTableExtractor(props);

    private TableExtractContext ctx() {
        return new TableExtractContext(1L, 2L, "xlsx", "a.xlsx", "Asia/Shanghai",
                System.currentTimeMillis() + 30_000L);
    }

    private TableExtractionResult extract(XSSFWorkbook workbook) throws Exception {
        try (ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            workbook.write(out);
            byte[] bytes = out.toByteArray();
            return extractor.extract(new ByteArrayInputStream(bytes), ctx());
        } finally {
            workbook.close();
        }
    }

    private static void header(XSSFSheet sheet, int row, String... values) {
        XSSFRow r = sheet.createRow(row);
        for (int c = 0; c < values.length; c++) {
            r.createCell(c).setCellValue(values[c]);
        }
    }

    private static void row(XSSFSheet sheet, int index, Object... values) {
        XSSFRow r = sheet.createRow(index);
        for (int c = 0; c < values.length; c++) {
            if (values[c] instanceof Number number) {
                r.createCell(c).setCellValue(number.doubleValue());
            } else if (values[c] != null) {
                r.createCell(c).setCellValue(String.valueOf(values[c]));
            }
        }
    }

    @Test
    void extractsTwoSheetsWithNamesAndCaption() throws Exception {
        XSSFWorkbook wb = new XSSFWorkbook();
        header(wb.createSheet("明细"), 0, "客户", "金额");
        row(wb.getSheet("明细"), 1, "甲", 100);
        row(wb.getSheet("明细"), 2, "乙", 200);
        header(wb.createSheet("汇总"), 0, "项目", "数量");
        row(wb.getSheet("汇总"), 1, "合计", 3);

        TableExtractionResult result = extract(wb);

        assertThat(result.tables()).hasSize(2);
        TableBlock first = result.tables().get(0);
        assertThat(first.sourceType()).isEqualTo(TableBlock.SourceType.XLSX);
        assertThat(first.sheetName()).isEqualTo("明细");
        assertThat(first.caption()).isEqualTo("明细");
        assertThat(first.sourceRef()).isEqualTo("sheet:明细");
        assertThat(first.headerRowCount()).isEqualTo(1);
        assertThat(first.columnCount()).isEqualTo(2);
        assertThat(first.dataRowCount()).isEqualTo(2);
        assertThat(result.tables().get(1).caption()).isEqualTo("汇总");
    }

    @Test
    void expandsMergedRegionToEveryLogicalPosition() throws Exception {
        XSSFWorkbook wb = new XSSFWorkbook();
        XSSFSheet sheet = wb.createSheet("合并");
        header(sheet, 0, "汇总", "金额");
        sheet.addMergedRegion(new CellRangeAddress(0, 0, 0, 1));
        row(sheet, 1, "甲", 100);
        row(sheet, 2, "乙", 200);

        TableExtractionResult result = extract(wb);

        TableBlock block = result.tables().get(0);
        TableCell left = block.rows().get(0).cells().get(0);
        TableCell right = block.rows().get(0).cells().get(1);
        assertThat(left.merged()).isTrue();
        assertThat(left.mergeColSpan()).isEqualTo(2);
        assertThat(right.valueText()).isEqualTo("汇总");
        assertThat(right.colIndex()).isEqualTo(1);
        assertThat(block.mergedCellCount()).isEqualTo(2);
    }

    @Test
    void readsFormulaCachedValueAndFlagsMissingCache() throws Exception {
        XSSFWorkbook wb = new XSSFWorkbook();
        XSSFSheet sheet = wb.createSheet("公式");
        header(sheet, 0, "项目", "金额");
        row(sheet, 1, "甲", null);
        XSSFCell cached = sheet.getRow(1).createCell(1);
        cached.setCellValue(1200d);
        cached.setCellFormula("1000+200");
        row(sheet, 2, "乙", null);
        XSSFCell noCache = sheet.getRow(2).createCell(1);
        noCache.setCellFormula("A2*2");

        TableExtractionResult result = extract(wb);

        List<TableCell> cells = result.tables().get(0).rows().stream()
                .flatMap(r -> r.cells().stream()).toList();
        TableCell formulaCell = cells.stream().filter(c -> c.rowIndex() == 1 && c.colIndex() == 1)
                .findFirst().orElseThrow();
        assertThat(formulaCell.rawText()).contains("1000+200");
        assertThat(formulaCell.valueNum()).isEqualByComparingTo(BigDecimal.valueOf(1200));
        TableCell missing = cells.stream().filter(c -> c.rowIndex() == 2 && c.colIndex() == 1)
                .findFirst().orElseThrow();
        assertThat(missing.valueType()).isEqualTo(TableCell.CellType.EMPTY);
        assertThat(missing.warnings()).contains("FORMULA_NO_CACHE");
        assertThat(missing.rawText()).contains("A2*2");
    }

    @Test
    void convertsDatesWithEpochAndTimezoneFor1900And1904() throws Exception {
        TableExtractionResult classic = extract(dateWorkbook(false));
        TableExtractionResult mac = extract(dateWorkbook(true));

        TableCell classicCell = firstDataCell(classic, 1, 1);
        assertThat(classicCell.valueType()).isEqualTo(TableCell.CellType.DATE);
        assertThat(classicCell.valueDate().toLocalDate()).isEqualTo(LocalDate.of(2026, 1, 5));
        assertThat(classicCell.valueEpochMs()).isNotNull();
        assertThat(classicCell.valueEpochMs()).as("epoch 必须按 app.table.timezone 换算")
                .isEqualTo(classicCell.valueDate().atZone(java.time.ZoneId.of("Asia/Shanghai"))
                        .toInstant().toEpochMilli());
        assertThat(classicCell.valueText()).isEqualTo("2026-01-05");

        TableCell macCell = firstDataCell(mac, 1, 1);
        assertThat(macCell.valueDate().toLocalDate()).isEqualTo(LocalDate.of(2026, 1, 5));
    }

    private XSSFWorkbook dateWorkbook(boolean date1904) {
        XSSFWorkbook wb = new XSSFWorkbook();
        if (date1904) {
            var pr = wb.getCTWorkbook().getWorkbookPr();
            if (pr == null) {
                pr = wb.getCTWorkbook().addNewWorkbookPr();
            }
            pr.setDate1904(true);
        }
        XSSFSheet sheet = wb.createSheet("日期");
        header(sheet, 0, "客户", "日期");
        XSSFRow row = sheet.createRow(1);
        row.createCell(0).setCellValue("甲");
        XSSFCell cell = row.createCell(1);
        cell.setCellValue(LocalDate.of(2026, 1, 5));
        CreationHelper helper = wb.getCreationHelper();
        CellStyle style = wb.createCellStyle();
        style.setDataFormat(helper.createDataFormat().getFormat("yyyy-mm-dd"));
        cell.setCellStyle(style);
        row(sheet, 2, "乙", "2026-01-06");
        return wb;
    }

    private static TableCell firstDataCell(TableExtractionResult result, int rowIdx, int colIdx) {
        return result.tables().get(0).rows().stream()
                .flatMap(r -> r.cells().stream())
                .filter(c -> c.rowIndex() == rowIdx && c.colIndex() == colIdx)
                .findFirst().orElseThrow();
    }

    @Test
    void keepsMoneyAndNumberTypes() throws Exception {
        XSSFWorkbook wb = new XSSFWorkbook();
        XSSFSheet sheet = wb.createSheet("金额");
        header(sheet, 0, "客户", "金额", "数量");
        XSSFRow row = sheet.createRow(1);
        row.createCell(0).setCellValue("甲");
        XSSFCell money = row.createCell(1);
        money.setCellValue(1234.5);
        CellStyle style = wb.createCellStyle();
        style.setDataFormat(wb.getCreationHelper().createDataFormat()
                .getFormat("#,##0.00\"元\""));
        money.setCellStyle(style);
        row.createCell(2).setCellValue(3);
        row(sheet, 2, "乙", 10.0, 4);

        TableExtractionResult result = extract(wb);

        TableCell moneyCell = firstDataCell(result, 1, 1);
        assertThat(moneyCell.valueType()).isEqualTo(TableCell.CellType.MONEY);
        assertThat(moneyCell.valueNum()).isEqualByComparingTo(BigDecimal.valueOf(1234.5));
        assertThat(firstDataCell(result, 1, 2).valueType())
                .isEqualTo(TableCell.CellType.NUMBER);
    }

    @Test
    void skipsHiddenRowsAndColumnsWithWarnings() throws Exception {
        XSSFWorkbook wb = new XSSFWorkbook();
        XSSFSheet sheet = wb.createSheet("隐藏");
        header(sheet, 0, "客户", "金额", "备注");
        row(sheet, 1, "甲", 100, "可见");
        row(sheet, 2, "乙", 200, "隐藏列");
        sheet.getRow(2).setZeroHeight(true);               // 隐藏整行
        sheet.setColumnHidden(2, true);                    // 隐藏第 3 列

        TableExtractionResult result = extract(wb);

        TableBlock block = result.tables().get(0);
        assertThat(block.dataRowCount()).as("隐藏行被跳过").isEqualTo(1);
        assertThat(block.columnCount()).as("隐藏列被跳过").isEqualTo(2);
        assertThat(result.warnings()).contains("HIDDEN_ROWS_SKIPPED");
    }

    @Test
    void splitsTwoTablesInOneSheetByBlankRows() throws Exception {
        XSSFWorkbook wb = new XSSFWorkbook();
        XSSFSheet sheet = wb.createSheet("双表");
        header(sheet, 0, "客户", "金额");
        row(sheet, 1, "甲", 100);
        header(sheet, 4, "项目", "数量");
        row(sheet, 5, "乙", 2);
        row(sheet, 6, "丙", 3);

        TableExtractionResult result = extract(wb);

        assertThat(result.tables()).as("连续空行切出新表").hasSize(2);
        assertThat(result.tables().get(1).caption()).isEqualTo("双表#2");
        assertThat(result.tables().get(1).headerRowCount()).isEqualTo(1);
        assertThat(result.tables().get(1).dataRowCount()).isEqualTo(2);
    }

    @Test
    void emptySheetIsSkipped() throws Exception {
        XSSFWorkbook wb = new XSSFWorkbook();
        wb.createSheet("空表");
        header(wb.createSheet("有表"), 0, "客户", "金额");
        row(wb.getSheet("有表"), 1, "甲", 100);

        TableExtractionResult result = extract(wb);

        assertThat(result.tables()).hasSize(1);
        assertThat(result.tables().get(0).sheetName()).isEqualTo("有表");
    }

    @Test
    void hugeDimensionDoesNotPreallocateOrOom() throws Exception {
        XSSFWorkbook wb = new XSSFWorkbook();
        XSSFSheet sheet = wb.createSheet("稀疏");
        header(sheet, 0, "客户", "金额");
        row(sheet, 1, "甲", 100);
        sheet.createRow(1_000_000).createCell(0).setCellValue("远端");

        TableExtractionResult result = extract(wb);

        // 只有两段非连续行 → 远端那行单独成块因 <2 行被丢弃（PARTIAL）
        assertThat(result.tables()).hasSize(1);
        assertThat(result.tables().get(0).dataRowCount()).isEqualTo(1);
        assertThat(result.status()).isEqualTo(TableExtractionResult.Status.PARTIAL);
    }

    @Test
    void rowLimitTruncatesAndMarksPartial() throws Exception {
        props.setMaxRowsPerTable(3);
        XSSFWorkbook wb = new XSSFWorkbook();
        XSSFSheet sheet = wb.createSheet("大表");
        header(sheet, 0, "序号", "金额");
        for (int r = 1; r <= 6; r++) {
            row(sheet, r, r, r * 10);
        }

        TableExtractionResult result = extract(wb);

        TableBlock block = result.tables().get(0);
        assertThat(block.rows()).hasSize(3);
        assertThat(block.warnings()).contains("ROW_LIMIT");
        assertThat(result.status()).isEqualTo(TableExtractionResult.Status.PARTIAL);
    }

    @Test
    void expandsMergedRegionInBlockAfterBlankRows() throws Exception {
        XSSFWorkbook wb = new XSSFWorkbook();
        XSSFSheet sheet = wb.createSheet("错位");
        header(sheet, 0, "客户", "金额");
        row(sheet, 1, "甲", 100);
        header(sheet, 4, "汇总", "金额");
        sheet.addMergedRegion(new CellRangeAddress(4, 4, 0, 1));
        row(sheet, 5, "", 200);

        TableExtractionResult result = extract(wb);

        assertThat(result.tables()).as("空白行后仍切出第二张表").hasSize(2);
        TableBlock second = result.tables().get(1);
        assertThat(second.rows().get(0).cells().get(0).merged()).isTrue();
        assertThat(second.rows().get(0).cells().get(1).valueText()).isEqualTo("汇总");
        assertThat(second.mergedCellCount()).isEqualTo(2);
    }

    @Test
    void emptyMergedOriginDoesNotCountAsNonEmpty() throws Exception {
        XSSFWorkbook wb = new XSSFWorkbook();
        XSSFSheet sheet = wb.createSheet("空合并");
        header(sheet, 0, "客户", "金额", "备注");
        row(sheet, 1, "甲", 100, null);
        row(sheet, 2, "乙", null, null);
        sheet.addMergedRegion(new CellRangeAddress(2, 2, 1, 2));   // 合并区里没值

        TableExtractionResult result = extract(wb);

        TableBlock block = result.tables().get(0);
        assertThat(block.nonEmptyCellCount()).as("空 origin 的副本不计数").isEqualTo(6);
        assertThat(block.rows().get(2).cells().get(1).valueType())
                .isEqualTo(TableCell.CellType.EMPTY);
    }

    @Test
    void giantMergedRegionIsSkippedWithWarning() throws Exception {
        props.setMaxCellsPerTable(100);
        XSSFWorkbook wb = new XSSFWorkbook();
        XSSFSheet sheet = wb.createSheet("巨合并");
        XSSFRow header = sheet.createRow(0);
        for (int c = 0; c < 51; c++) {
            header.createCell(c).setCellValue("字段" + c);
        }
        XSSFRow data = sheet.createRow(1);
        for (int c = 0; c < 51; c++) {
            data.createCell(c).setCellValue(c);
        }
        sheet.addMergedRegion(new CellRangeAddress(0, 2, 0, 50));   // 3×51=153 > 100

        TableExtractionResult result = extract(wb);

        assertThat(result.warnings()).contains("MERGE_TOO_LARGE");
        TableBlock block = result.tables().get(0);
        assertThat(block.mergedCellCount()).isZero();
    }

    @Test
    void cumulativeMergeBudgetCapsExpansion() throws Exception {
        props.setMaxCellsPerTable(450);
        props.setMaxMergedRegions(1000);
        XSSFWorkbook wb = new XSSFWorkbook();
        XSSFSheet sheet = wb.createSheet("累计预算");
        for (int r = 0; r < 300; r++) {
            XSSFRow row = sheet.createRow(r);
            row.createCell(0).setCellValue("r" + r);
            row.createCell(1).setCellValue(r);
        }
        sheet.addMergedRegion(new CellRangeAddress(0, 99, 0, 1));
        sheet.addMergedRegion(new CellRangeAddress(100, 199, 0, 1));
        sheet.addMergedRegion(new CellRangeAddress(200, 299, 0, 1));

        TableExtractionResult result = extract(wb);

        TableBlock block = result.tables().get(0);
        assertThat(result.warnings()).contains("MERGE_TOO_LARGE");
        assertThat(block.mergedCellCount()).as("累计展开不得超出 maxCellsPerTable")
                .isLessThanOrEqualTo(450);
        assertThat(block.mergedCellCount()).as("前两个区域应展开").isGreaterThanOrEqualTo(400);
    }

    /** 直接调用合并映射：填充循环内的 deadline 检查必须在超时后中止（注入判定，避免时序抖动）。 */
    @Test
    void deadlineInsideMergeFillThrowsTimeout() throws Exception {
        XSSFWorkbook wb = new XSSFWorkbook();
        XSSFSheet sheet = wb.createSheet("deadline");
        List<XlsxTableExtractor.RowData> rows = new java.util.ArrayList<>();
        for (int r = 0; r < 300; r++) {
            XSSFRow row = sheet.createRow(r);
            row.createCell(0).setCellValue("r" + r);
            row.createCell(1).setCellValue(r);
            Map<Integer, XlsxTableExtractor.CellData> cells = new java.util.HashMap<>();
            cells.put(0, new XlsxTableExtractor.CellData("r" + r, null,
                    TableCell.CellType.TEXT, null, null, null, List.of()));
            cells.put(1, new XlsxTableExtractor.CellData(String.valueOf(r), null,
                    TableCell.CellType.NUMBER, java.math.BigDecimal.valueOf(r), null, null,
                    List.of()));
            rows.add(new XlsxTableExtractor.RowData(r, cells));
        }
        sheet.addMergedRegion(new CellRangeAddress(0, 299, 0, 1));
        java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        // 前 3 次判定（入口 / 取列表后 / 区域循环）通过，第 4 次（填充到第 256 格）才过期
        java.util.function.BooleanSupplier expired = () -> calls.incrementAndGet() > 3;
        List<String> warnings = new java.util.ArrayList<>();

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> extractor.mergedRegions(sheet,
                        rows, 2, 100_000, expired, warnings))
                .isInstanceOf(java.util.concurrent.TimeoutException.class);
    }

    @Test
    void onlyXlsxIsSupported() {
        assertThat(extractor.supports("xlsx")).isTrue();
        assertThat(extractor.supports("xlsm")).isFalse();
        assertThat(extractor.supports("xls")).isFalse();
        assertThat(extractor.version()).startsWith("poi-");
    }

    @Test
    void writesDrillFixture() throws Exception {
        XSSFWorkbook wb = new XSSFWorkbook();
        XSSFSheet sheet = wb.createSheet("成绩");
        header(sheet, 0, "班级", "姓名", "学号", "金额", "日期", "客户编号XD");
        for (int r = 1; r <= 6; r++) {
            XSSFRow row = sheet.createRow(r);
            row.createCell(0).setCellValue(r % 2 == 0 ? "一班" : "二班");
            row.createCell(1).setCellValue("学生" + r);
            row.createCell(2).setCellValue("2026000" + r);
            row.createCell(3).setCellValue(1000 + r * 10);
            XSSFCell date = row.createCell(4);
            date.setCellValue(java.time.LocalDate.of(2026, 1, r));
            CellStyle dateStyle = wb.createCellStyle();
            dateStyle.setDataFormat(wb.getCreationHelper().createDataFormat()
                    .getFormat("yyyy-mm-dd"));
            date.setCellStyle(dateStyle);
            row.createCell(5).setCellValue(r % 2 == 0 ? "user" + r + "@example.com"
                    : "1380013800" + r);
        }
        header(wb.createSheet("汇总"), 0, "项目", "数量");
        row(wb.getSheet("汇总"), 1, "合计", 21);

        java.nio.file.Path dir = java.nio.file.Path.of("target", "table-fixtures");
        java.nio.file.Files.createDirectories(dir);
        try (ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            wb.write(out);
            java.nio.file.Files.write(dir.resolve("drill.xlsx"), out.toByteArray());
        } finally {
            wb.close();
        }
    }

    @Test
    void macroWorkbookIsRejectedAsUnsupported() throws Exception {
        java.io.ByteArrayOutputStream zipOut = new java.io.ByteArrayOutputStream();
        try (java.util.zip.ZipOutputStream zip = new java.util.zip.ZipOutputStream(zipOut)) {
            zip.putNextEntry(new java.util.zip.ZipEntry("[Content_Types].xml"));
            zip.write("<Types/>".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            zip.closeEntry();
            zip.putNextEntry(new java.util.zip.ZipEntry("xl/vbaProject.bin"));
            zip.write(new byte[]{1, 2, 3});
            zip.closeEntry();
        }

        TableExtractionResult result = extractor.extract(
                new ByteArrayInputStream(zipOut.toByteArray()), ctx());

        assertThat(result.status()).isEqualTo(TableExtractionResult.Status.UNSUPPORTED);
    }
}