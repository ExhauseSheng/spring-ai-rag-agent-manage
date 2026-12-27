package com.example.ragagent.manage.admin.table;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.apache.poi.xwpf.usermodel.XWPFTableCell;
import org.apache.poi.xwpf.usermodel.XWPFTableRow;
import org.junit.jupiter.api.Test;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTTcPr;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.STMerge;

/**
 * DOCX 表提取：多表顺序 / caption / gridSpan / vMerge / 多行表头 / 单元格换行 /
 * 空表与单列 / 上限截断。fixture 全部用 POI 现场构造（无二进制入库）。
 */
class DocxTableExtractorTest {

    private final TableProperties props = new TableProperties();
    private final DocxTableExtractor extractor = new DocxTableExtractor(props);

    private TableExtractContext ctx() {
        return new TableExtractContext(1L, 2L, "docx", "a.docx", "Asia/Shanghai",
                System.currentTimeMillis() + 30_000L);
    }

    private TableExtractionResult extract(byte[] bytes) throws Exception {
        return extractor.extract(new ByteArrayInputStream(bytes), ctx());
    }

    private static byte[] toBytes(XWPFDocument doc) throws Exception {
        try (ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            doc.write(out);
            return out.toByteArray();
        } finally {
            doc.close();
        }
    }

    private static void setText(XWPFTable table, int row, int col, String text) {
        table.getRow(row).getCell(col).setText(text);
    }

    private static void gridSpan(XWPFTableRow row, int col, int span) {
        XWPFTableCell cell = row.getCell(col);
        CTTcPr tcPr = cell.getCTTc().isSetTcPr() ? cell.getCTTc().getTcPr()
                : cell.getCTTc().addNewTcPr();
        tcPr.addNewGridSpan().setVal(java.math.BigInteger.valueOf(span));
    }

    private static void vMergeRestart(XWPFTableRow row, int col) {
        XWPFTableCell cell = row.getCell(col);
        CTTcPr tcPr = cell.getCTTc().isSetTcPr() ? cell.getCTTc().getTcPr()
                : cell.getCTTc().addNewTcPr();
        tcPr.addNewVMerge().setVal(STMerge.RESTART);
    }

    private static void vMergeContinue(XWPFTableRow row, int col) {
        XWPFTableCell cell = row.getCell(col);
        CTTcPr tcPr = cell.getCTTc().isSetTcPr() ? cell.getCTTc().getTcPr()
                : cell.getCTTc().addNewTcPr();
        tcPr.addNewVMerge();
    }

    @Test
    void extractsSingleTableWithCaptionAndHeading() throws Exception {
        XWPFDocument doc = new XWPFDocument();
        doc.createParagraph().setStyle("Heading1");
        doc.createParagraph().createRun().setText("第一章 明细");
        doc.createParagraph().createRun().setText("表 1 客户应收明细");
        XWPFTable table = doc.createTable(2, 3);
        setText(table, 0, 0, "客户名称");
        setText(table, 0, 1, "日期");
        setText(table, 0, 2, "金额");
        setText(table, 1, 0, "甲公司");
        setText(table, 1, 1, "2026-01-05");
        setText(table, 1, 2, "1200");

        TableExtractionResult result = extract(toBytes(doc));

        assertThat(result.status()).isEqualTo(TableExtractionResult.Status.EXTRACTED);
        assertThat(result.tables()).hasSize(1);
        TableBlock block = result.tables().get(0);
        assertThat(block.tableIndex()).isZero();
        assertThat(block.caption()).isEqualTo("表 1 客户应收明细");
        assertThat(block.sourceRef()).isNotNull();
        assertThat(block.headerRowCount()).isEqualTo(1);
        assertThat(block.columnCount()).isEqualTo(3);
        assertThat(block.dataRowCount()).isEqualTo(1);
        assertThat(block.rows().get(0).rowType()).isEqualTo(TableRow.RowType.HEADER);
        assertThat(block.columns().get(1).headerPath()).isEqualTo("日期");
        assertThat(block.rows().get(1).cells().get(0).valueText()).isEqualTo("甲公司");
        assertThat(block.nonEmptyCellCount()).isEqualTo(6);
    }

    @Test
    void keepsDocumentOrderForTwoTablesWithParagraphBetween() throws Exception {
        XWPFDocument doc = new XWPFDocument();
        doc.createParagraph().createRun().setText("第一张表");
        XWPFTable first = doc.createTable(2, 2);
        setText(first, 0, 0, "名称");
        setText(first, 0, 1, "数量");
        setText(first, 1, 0, "甲");
        setText(first, 1, 1, "1");
        doc.createParagraph().createRun().setText("两表之间的段落");
        doc.createParagraph().createRun().setText("第二张表");
        XWPFTable second = doc.createTable(2, 2);
        setText(second, 0, 0, "名称");
        setText(second, 0, 1, "数量");
        setText(second, 1, 0, "乙");
        setText(second, 1, 1, "2");

        TableExtractionResult result = extract(toBytes(doc));

        assertThat(result.tables()).hasSize(2);
        assertThat(result.tables().get(0).caption()).isEqualTo("第一张表");
        assertThat(result.tables().get(1).caption()).isEqualTo("第二张表");
        assertThat(result.tables().get(1).tableIndex()).isEqualTo(1);
    }

    @Test
    void expandsGridSpanAcrossLogicalColumns() throws Exception {
        XWPFDocument doc = new XWPFDocument();
        XWPFTable table = doc.createTable(2, 3);
        table.getRow(0).removeCell(1);              // 第一行 2 个物理单元格，首格 gridSpan=2 → 3 列
        gridSpan(table.getRow(0), 0, 2);
        setText(table, 0, 0, "合并表头");
        setText(table, 0, 1, "第三列");
        setText(table, 1, 0, "a");
        setText(table, 1, 1, "b");
        setText(table, 1, 2, "c");

        TableExtractionResult result = extract(toBytes(doc));

        TableBlock block = result.tables().get(0);
        assertThat(block.columnCount()).isEqualTo(3);
        TableCell first = block.rows().get(0).cells().get(0);
        TableCell second = block.rows().get(0).cells().get(1);
        assertThat(first.merged()).isTrue();
        assertThat(first.mergeColSpan()).isEqualTo(2);
        assertThat(first.mergeOriginRow()).isZero();
        assertThat(first.mergeOriginCol()).isZero();
        assertThat(second.valueText()).as("gridSpan 副本保留原值").isEqualTo("合并表头");
        assertThat(block.rows().get(0).cells()).extracting(TableCell::colIndex)
                .as("H1：合并展开后每个逻辑位置必须有独立列号").containsExactly(0, 1, 2);
        assertThat(second.colIndex()).isEqualTo(1);
        assertColumnInvariant(block);
        assertThat(block.rows().get(0).cells().get(2).valueText()).isEqualTo("第三列");
    }

    @Test
    void expandsVerticalMergeAndReportsOriginAndSpan() throws Exception {
        XWPFDocument doc = new XWPFDocument();
        XWPFTable table = doc.createTable(3, 2);
        setText(table, 0, 0, "类别");
        setText(table, 0, 1, "金额");
        vMergeRestart(table.getRow(1), 0);
        setText(table, 1, 0, "食品");
        setText(table, 1, 1, "10");
        vMergeContinue(table.getRow(2), 0);
        setText(table, 2, 0, "");
        setText(table, 2, 1, "20");

        TableExtractionResult result = extract(toBytes(doc));

        TableBlock block = result.tables().get(0);
        TableCell origin = block.rows().get(1).cells().get(0);
        TableCell copy = block.rows().get(2).cells().get(0);
        assertThat(origin.merged()).isTrue();
        assertThat(origin.mergeRowSpan()).isEqualTo(2);
        assertThat(copy.merged()).isTrue();
        assertThat(copy.valueText()).isEqualTo("食品");
        assertThat(copy.mergeOriginRow()).isEqualTo(1);
        assertThat(copy.mergeOriginCol()).isZero();
        assertThat(block.mergedCellCount()).isEqualTo(2);
    }

    @Test
    void detectsTwoRowHeaderWhenFirstRowHasMergedCells() throws Exception {
        XWPFDocument doc = new XWPFDocument();
        XWPFTable table = doc.createTable(3, 3);
        table.getRow(0).removeCell(1);                 // 首行合并 → 强多行表头信号
        gridSpan(table.getRow(0), 0, 2);
        setText(table, 0, 0, "订单明细");
        setText(table, 0, 1, "金额");
        setText(table, 1, 0, "编号");
        setText(table, 1, 1, "单价");
        setText(table, 1, 2, "数量");
        setText(table, 2, 0, "A-1");
        setText(table, 2, 1, "99");
        setText(table, 2, 2, "3");

        TableExtractionResult result = extract(toBytes(doc));

        TableBlock block = result.tables().get(0);
        assertThat(block.headerRowCount()).isEqualTo(2);
        assertThat(block.columns().get(1).headerPath()).isEqualTo("订单明细 / 单价");
        assertThat(block.columns().get(2).headerPath()).isEqualTo("金额 / 数量");
        assertColumnInvariant(block);
        assertThat(block.rows().get(2).rowType()).isEqualTo(TableRow.RowType.DATA);
    }

    @Test
    void normalizesCellNewlinesAndWarns() throws Exception {
        XWPFDocument doc = new XWPFDocument();
        XWPFTable table = doc.createTable(2, 1);
        setText(table, 0, 0, "备注");
        XWPFTableCell cell = table.getRow(1).getCell(0);
        cell.getParagraphs().get(0).createRun().setText("第一行");
        cell.addParagraph().createRun().setText("第二行");

        TableExtractionResult result = extract(toBytes(doc));

        TableCell cellValue = result.tables().get(0).rows().get(1).cells().get(0);
        assertThat(cellValue.valueText()).isEqualTo("第一行 第二行");
        assertThat(result.tables().get(0).warnings()).contains("CELL_NEWLINE");
    }

    @Test
    void keepsSingleColumnTableAndEmptyTableDoesNotBreakExtraction() throws Exception {
        XWPFDocument doc = new XWPFDocument();
        XWPFTable table = doc.createTable(2, 1);
        setText(table, 0, 0, "项目");
        setText(table, 1, 0, "只一列");
        doc.createTable(1, 1);

        TableExtractionResult result = extract(toBytes(doc));

        assertThat(result.tables()).hasSize(2);
        assertThat(result.tables().get(0).columnCount()).isEqualTo(1);
        assertThat(result.tables().get(1).nonEmptyCellCount()).isZero();
    }

    @Test
    void truncatesRowsAtConfiguredLimitAndMarksPartial() throws Exception {
        props.setMaxRowsPerTable(3);
        XWPFDocument doc = new XWPFDocument();
        XWPFTable table = doc.createTable(6, 2);
        for (int r = 0; r < 6; r++) {
            setText(table, r, 0, "c" + r);
            setText(table, r, 1, String.valueOf(r));
        }

        TableExtractionResult result = extract(toBytes(doc));

        TableBlock block = result.tables().get(0);
        assertThat(block.rows()).hasSize(3);
        assertThat(block.warnings()).contains("ROW_LIMIT");
        assertThat(result.status()).isEqualTo(TableExtractionResult.Status.PARTIAL);
    }

    @Test
    void noTableDocumentReturnsNone() throws Exception {
        XWPFDocument doc = new XWPFDocument();
        doc.createParagraph().createRun().setText("纯段落，没有表格");

        TableExtractionResult result = extract(toBytes(doc));

        assertThat(result.status()).isEqualTo(TableExtractionResult.Status.NONE);
        assertThat(result.tables()).isEmpty();
    }

    /** 给 app 级演练落一份可上传的 fixture（两份表 + 合并 + 两行表头）。 */
    @Test
    void writesDrillFixtureForManualUpload() throws Exception {
        XWPFDocument doc = new XWPFDocument();
        doc.createParagraph().setStyle("Heading1");
        doc.createParagraph().createRun().setText("附件 A 合同明细");
        doc.createParagraph().createRun().setText("表 A-1 客户应收");
        XWPFTable table = doc.createTable(4, 3);
        setText(table, 0, 0, "客户名称");
        setText(table, 0, 1, "日期");
        setText(table, 0, 2, "金额");
        setText(table, 1, 0, "甲公司");
        setText(table, 1, 1, "2026-01-05");
        setText(table, 1, 2, "1200");
        setText(table, 2, 0, "乙公司");
        setText(table, 2, 1, "2026-01-06");
        setText(table, 2, 2, "3400");
        setText(table, 3, 0, "合计");
        setText(table, 3, 1, "");
        setText(table, 3, 2, "4600");
        doc.createParagraph().createRun().setText("表 A-2 交付计划");
        XWPFTable second = doc.createTable(2, 2);
        setText(second, 0, 0, "阶段");
        setText(second, 0, 1, "日期");
        setText(second, 1, 0, "验收");
        setText(second, 1, 1, "2026-02-01");

        Path dir = Path.of("target", "table-fixtures");
        Files.createDirectories(dir);
        Files.write(dir.resolve("contract.docx"), toBytes(doc));

        // H1 回归 fixture：首行 gridSpan 横合并（旧实现会因重复 colIndex 整篇落库失败）
        XWPFDocument mergedDoc = new XWPFDocument();
        XWPFTable mergedTable = mergedDoc.createTable(2, 3);
        mergedTable.getRow(0).removeCell(1);
        gridSpan(mergedTable.getRow(0), 0, 2);
        setText(mergedTable, 0, 0, "汇总");
        setText(mergedTable, 0, 1, "金额");
        setText(mergedTable, 1, 0, "甲");
        setText(mergedTable, 1, 1, "100");
        setText(mergedTable, 1, 2, "备注");
        Files.write(dir.resolve("merged.docx"), toBytes(mergedDoc));

        // 两张表：A-1 首行 gridSpan=3；A-2 普通 2×2（任一表失败会拖垮整篇）
        XWPFDocument twoDoc = new XWPFDocument();
        twoDoc.createParagraph().createRun().setText("表 A-1 汇总");
        XWPFTable first = twoDoc.createTable(3, 3);
        first.getRow(0).removeCell(2);
        first.getRow(0).removeCell(1);              // 首行只剩 1 个物理格，gridSpan=3 → 3 列
        gridSpan(first.getRow(0), 0, 3);
        setText(first, 0, 0, "汇总");
        setText(first, 1, 0, "甲");
        setText(first, 1, 1, "100");
        setText(first, 1, 2, "2026-01-01");
        setText(first, 2, 0, "乙");
        setText(first, 2, 1, "200");
        setText(first, 2, 2, "2026-01-02");
        twoDoc.createParagraph().createRun().setText("表 A-2 明细");
        XWPFTable secondTable = twoDoc.createTable(2, 2);
        setText(secondTable, 0, 0, "名称");
        setText(secondTable, 0, 1, "数量");
        setText(secondTable, 1, 0, "丙");
        setText(secondTable, 1, 1, "3");
        Files.write(dir.resolve("twotables.docx"), toBytes(twoDoc));

        // R1 fixture：2 行表头（首行合并）+ 3 条数据，前两条数据的「产品」列纵向合并
        XWPFDocument vmergeDoc = new XWPFDocument();
        XWPFTable vtable = vmergeDoc.createTable(5, 3);
        vtable.getRow(0).removeCell(2);
        vtable.getRow(0).removeCell(1);
        gridSpan(vtable.getRow(0), 0, 3);
        setText(vtable, 0, 0, "客户明细");
        setText(vtable, 1, 0, "客户");
        setText(vtable, 1, 1, "产品");
        setText(vtable, 1, 2, "金额");
        setText(vtable, 2, 0, "甲公司");
        vMergeRestart(vtable.getRow(2), 1);
        setText(vtable, 2, 1, "软件许可");
        setText(vtable, 2, 2, "1200");
        setText(vtable, 3, 0, "乙公司");
        vMergeContinue(vtable.getRow(3), 1);
        setText(vtable, 3, 1, "");
        setText(vtable, 3, 2, "800");
        setText(vtable, 4, 0, "丙公司");
        vMergeContinue(vtable.getRow(4), 1);
        setText(vtable, 4, 1, "");
        setText(vtable, 4, 2, "600");
        Files.write(dir.resolve("vmerge-origin-in-data.docx"), toBytes(vmergeDoc));
    }

    @Test
    void versionIsStableAndBounded() {
        assertThat(extractor.version()).isNotBlank().hasSizeLessThanOrEqualTo(32);
        assertThat(extractor.supports("docx")).isTrue();
        assertThat(extractor.supports("md")).isFalse();
    }

    /**
     * 深审 P1：本组件**不得**改 POI 的全局 zip 防护——默认关也会加载 bean，静态改值等于
     * 全站 docx/Tika 的 zip bomb 阈值被下调。
     *
     * <p>断言口径是「构造前后不变」而不是字面 0.01：本环境里 POI/Tika 运行时把它设成
     * {@code -1.0}（第三方在 classpath 上改了全局默认），写死 0.01 会把别人的行为算到我们头上；
     * 「构造器不改全局」才是本组件要守的契约，且变异（静态设 0.001）仍会转红。</p>
     */
    @Test
    void doesNotWeakenPoiGlobalZipProtection() {
        double before = org.apache.poi.openxml4j.util.ZipSecureFile.getMinInflateRatio();

        new DocxTableExtractor(new TableProperties());

        assertThat(org.apache.poi.openxml4j.util.ZipSecureFile.getMinInflateRatio())
                .as("表格提取组件不得修改 POI 全局 zip 防护阈值（构造前 %s）", before)
                .isEqualTo(before);
    }

    /**
     * 同一契约的**静态**证据：源码里不允许出现 {@code setMinInflateRatio}——光测运行时值会被
     * 「类已初始化过」掩盖（静态块只在首次加载执行），变异无法转红。
     */
    @Test
    void sourceNeverTouchesPoiGlobalZipRatio() throws Exception {
        String source = java.nio.file.Files.readString(java.nio.file.Path.of(
                "src", "main", "java", "com", "example", "ragagent", "manage", "admin",
                "table", "DocxTableExtractor.java"));

        assertThat(source)
                .as("不得在应用里改 POI 全局静态值（放宽 zip 防护）")
                .doesNotContain("setMinInflateRatio");
    }

    /**
     * 深审 P2-5：POI 6.0.0 用 {@code cell.insertNewTbl(cursor)} 造出的嵌套表**不会**出现在
     * {@code cell.getBodyElements()} 里（实测），无法稳定构造 fixture；因此这里只锁定
     * 「不把嵌套表当顶层表」这一可观测事实，`NESTED_TABLE_IGNORED` 仅保留代码路径（见回执）。
     */
    @Test
    void nestedTableIsNotExposedAsATopLevelTable() throws Exception {
        XWPFDocument doc = new XWPFDocument();
        XWPFTable table = doc.createTable(2, 2);
        setText(table, 0, 0, "名称");
        setText(table, 0, 1, "数量");
        setText(table, 1, 0, "甲");
        setText(table, 1, 1, "1");
        XWPFTableCell cell = table.getRow(1).getCell(1);
        try (org.apache.xmlbeans.XmlCursor cursor = cell.getCTTc().newCursor()) {
            cell.insertNewTbl(cursor);
        }

        TableExtractionResult result = extract(toBytes(doc));

        assertThat(result.tables()).hasSize(1);
        assertThat(result.tables().get(0).caption()).isEqualTo("表1");
    }

    @Test
    void writesCardDrillFixtures() throws Exception {
        XWPFDocument roster = new XWPFDocument();
        roster.createParagraph().createRun().setText("一年级三班花名册");
        XWPFTable table = roster.createTable(7, 5);
        String[][] headers = {{"班级", "姓名", "学号", "金额", "神秘列Z"}};
        for (int c = 0; c < headers[0].length; c++) {
            setText(table, 0, c, headers[0][c]);
        }
        for (int r = 1; r <= 6; r++) {
            setText(table, r, 0, r % 2 == 1 ? "一年级三班" : "一年级四班");
            setText(table, r, 1, "张三" + r);
            setText(table, r, 2, "2026000" + r);
            setText(table, r, 3, String.valueOf(r * 100));
            setText(table, r, 4, "说明" + r);
        }
        XWPFDocument notes = new XWPFDocument();
        notes.createParagraph().createRun().setText("注释明细");
        XWPFTable noteTable = notes.createTable(3, 2);
        setText(noteTable, 0, 0, "神秘列A");
        setText(noteTable, 0, 1, "神秘列B");
        for (int r = 1; r <= 2; r++) {
            setText(noteTable, r, 0, "甲" + r);
            setText(noteTable, r, 1, "乙" + r);
        }

        Path dir = Path.of("target", "table-fixtures");
        Files.createDirectories(dir);
        Files.write(dir.resolve("roster.docx"), toBytes(roster));
        Files.write(dir.resolve("notes.docx"), toBytes(notes));
    }

    @Test
    void helperRecognizesNumericAndDateRows() {
        assertThat(DocxTableExtractor.looksNumericOrDate("1,200")).isTrue();
        assertThat(DocxTableExtractor.looksNumericOrDate("2026-01-05")).isTrue();
        assertThat(DocxTableExtractor.looksNumericOrDate("甲公司")).isFalse();
    }

    /** H1 不变量：每个 TableRow 内 colIndex 必须严格唯一且覆盖 0..columnCount-1。 */
    private static void assertColumnInvariant(TableBlock block) {
        java.util.List<Integer> expected = new java.util.ArrayList<>();
        for (int c = 0; c < block.columnCount(); c++) {
            expected.add(c);
        }
        for (TableRow row : block.rows()) {
            assertThat(row.cells()).extracting(TableCell::colIndex)
                    .as("行 %d 的列号必须唯一且连续，否则落库会撞 uk_row_col", row.rowIndex())
                    .containsExactlyElementsOf(expected);
        }
    }

    /** H2 误判：settlement 形态（序号/项目/金额 + 3 条数据）不得吞数据行。 */
    @Test
    void settlementLikeTableKeepsAllDataRows() throws Exception {
        XWPFDocument doc = new XWPFDocument();
        XWPFTable table = doc.createTable(4, 3);
        setText(table, 0, 0, "序号");
        setText(table, 0, 1, "项目");
        setText(table, 0, 2, "金额");
        for (int r = 1; r <= 3; r++) {
            setText(table, r, 0, String.valueOf(r));
            setText(table, r, 1, "项目" + r);
            setText(table, r, 2, String.valueOf(100 * r));
        }

        TableExtractionResult result = extract(toBytes(doc));

        TableBlock block = result.tables().get(0);
        assertThat(block.headerRowCount()).isEqualTo(1);
        assertThat(block.dataRowCount()).isEqualTo(3);
        assertThat(block.rows().get(1).rowType()).isEqualTo(TableRow.RowType.DATA);
        assertColumnInvariant(block);
    }

    /** H2 误判：301 行大表只允许 1 行表头、其余 300 行都是数据。 */
    @Test
    void bigTableKeepsAllButOneRowAsData() throws Exception {
        XWPFDocument doc = new XWPFDocument();
        XWPFTable table = doc.createTable(301, 2);
        setText(table, 0, 0, "序号");
        setText(table, 0, 1, "金额");
        for (int r = 1; r <= 300; r++) {
            setText(table, r, 0, String.valueOf(r));
            setText(table, r, 1, String.valueOf(r * 10));
        }

        TableExtractionResult result = extract(toBytes(doc));

        TableBlock block = result.tables().get(0);
        assertThat(block.headerRowCount()).isEqualTo(1);
        assertThat(block.dataRowCount()).isEqualTo(300);
    }

    /** H2 漏判：新词（节点/标准/阶段/计划完成日）必须能识别成表头。 */
    @Test
    void recognizesNewHeaderWords() throws Exception {
        XWPFDocument doc = new XWPFDocument();
        XWPFTable table = doc.createTable(2, 3);
        setText(table, 0, 0, "节点");
        setText(table, 0, 1, "标准");
        setText(table, 0, 2, "计划完成日");
        setText(table, 1, 0, "基础验收");
        setText(table, 1, 1, "合格");
        setText(table, 1, 2, "2026-03-01");

        TableExtractionResult result = extract(toBytes(doc));

        assertThat(result.tables().get(0).headerRowCount()).isEqualTo(1);
        assertThat(result.tables().get(0).columns().get(0).headerPath()).isEqualTo("节点");
    }

    /** H2：全数字首行只能是数据（NUMERIC_START 不得单独成立）。 */
    @Test
    void allNumericFirstRowHasNoHeader() throws Exception {
        XWPFDocument doc = new XWPFDocument();
        XWPFTable table = doc.createTable(2, 2);
        setText(table, 0, 0, "1");
        setText(table, 0, 1, "2");
        setText(table, 1, 0, "3");
        setText(table, 1, 1, "4");

        TableExtractionResult result = extract(toBytes(doc));

        assertThat(result.tables().get(0).headerRowCount()).isZero();
        assertThat(result.tables().get(0).columns().get(0).headerText()).isNull();
    }

    /** H2：无强多行信号时（首行无合并、下一行无空格）最多 1 行表头。 */
    @Test
    void atMostOneHeaderRowWithoutStrongMultiRowSignal() throws Exception {
        XWPFDocument doc = new XWPFDocument();
        XWPFTable table = doc.createTable(3, 2);
        setText(table, 0, 0, "名称");
        setText(table, 0, 1, "数量");
        setText(table, 1, 0, "编号");
        setText(table, 1, 1, "单价");
        setText(table, 2, 0, "A-1");
        setText(table, 2, 1, "9");

        TableExtractionResult result = extract(toBytes(doc));

        assertThat(result.tables().get(0).headerRowCount()).as("无合并/无空格 → 只算 1 行")
                .isEqualTo(1);
    }

    /** R1：两行表头（首行合并）+ 数据行纵向合并 → 数据行不得被判成表头。 */
    @Test
    void dataRowVerticalMergeIsNotHeader() throws Exception {
        XWPFDocument doc = new XWPFDocument();
        XWPFTable table = doc.createTable(5, 3);
        table.getRow(0).removeCell(2);
        table.getRow(0).removeCell(1);
        gridSpan(table.getRow(0), 0, 3);
        setText(table, 0, 0, "客户明细");
        setText(table, 1, 0, "客户");
        setText(table, 1, 1, "产品");
        setText(table, 1, 2, "金额");
        setText(table, 2, 0, "甲公司");
        vMergeRestart(table.getRow(2), 1);
        setText(table, 2, 1, "软件许可");
        setText(table, 2, 2, "1200");
        setText(table, 3, 0, "乙公司");
        vMergeContinue(table.getRow(3), 1);
        setText(table, 3, 1, "");
        setText(table, 3, 2, "800");
        setText(table, 4, 0, "丙公司");
        vMergeContinue(table.getRow(4), 1);
        setText(table, 4, 1, "");
        setText(table, 4, 2, "600");

        TableExtractionResult result = extract(toBytes(doc));

        TableBlock block = result.tables().get(0);
        assertThat(block.headerRowCount()).as("R1：数据行 vMerge 不是表头信号").isEqualTo(2);
        assertThat(block.dataRowCount()).isEqualTo(3);
        assertThat(block.rows().get(2).rowType()).isEqualTo(TableRow.RowType.DATA);
        assertThat(block.rows().get(2).cells().get(0).valueText()).isEqualTo("甲公司");
        assertThat(block.nonEmptyCellCount()).isEqualTo(15);
        assertColumnInvariant(block);
    }

    /** R1 对照组 A：单行表头 + 数据 vMerge → 仍是 1 行表头。 */
    @Test
    void singleHeaderThenDataVerticalMergeStaysOneRow() throws Exception {
        XWPFDocument doc = new XWPFDocument();
        XWPFTable table = doc.createTable(3, 3);
        setText(table, 0, 0, "客户");
        setText(table, 0, 1, "产品");
        setText(table, 0, 2, "金额");
        setText(table, 1, 0, "甲公司");
        vMergeRestart(table.getRow(1), 1);
        setText(table, 1, 1, "软件许可");
        setText(table, 1, 2, "1200");
        setText(table, 2, 0, "乙公司");
        vMergeContinue(table.getRow(2), 1);
        setText(table, 2, 1, "");
        setText(table, 2, 2, "800");

        TableExtractionResult result = extract(toBytes(doc));

        assertThat(result.tables().get(0).headerRowCount()).isEqualTo(1);
    }

    /** R1 对照组 B：无表头 + 首行即数据（带 vMerge、全数字）→ header=0。 */
    @Test
    void numericFirstRowWithVerticalMergeHasNoHeader() throws Exception {
        XWPFDocument doc = new XWPFDocument();
        XWPFTable table = doc.createTable(2, 2);
        vMergeRestart(table.getRow(0), 0);
        setText(table, 0, 0, "1");
        setText(table, 0, 1, "2");
        vMergeContinue(table.getRow(1), 0);
        setText(table, 1, 0, "");
        setText(table, 1, 1, "3");

        TableExtractionResult result = extract(toBytes(doc));

        assertThat(result.tables().get(0).headerRowCount()).isZero();
    }
}