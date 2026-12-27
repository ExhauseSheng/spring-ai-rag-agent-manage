package com.example.ragagent.manage.admin.table;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;

/**
 * Markdown 管道表：对齐 / 无首尾管道 / {@code \|} 转义 / {@code <br>} / 代码围栏 / 多表 / 列数不齐。
 */
class MarkdownTableExtractorTest {

    private final TableProperties props = new TableProperties();
    private final MarkdownTableExtractor extractor = new MarkdownTableExtractor(props);

    private TableExtractionResult extract(String markdown) throws Exception {
        TableExtractContext ctx = new TableExtractContext(1L, 2L, "md", "a.md", "Asia/Shanghai",
                System.currentTimeMillis() + 30_000L);
        return extractor.extract(
                new ByteArrayInputStream(markdown.getBytes(StandardCharsets.UTF_8)), ctx);
    }

    @Test
    void extractsBasicTableWithHeadingCaption() throws Exception {
        String md = """
                # 报价单

                | 项目 | 金额 |
                |---|---|
                | 甲 | 100 |
                | 乙 | 200 |
                """;

        TableExtractionResult result = extract(md);

        assertThat(result.status()).isEqualTo(TableExtractionResult.Status.EXTRACTED);
        TableBlock block = result.tables().get(0);
        assertThat(block.caption()).isEqualTo("报价单");
        assertThat(block.sourceType()).isEqualTo(TableBlock.SourceType.MD);
        assertThat(block.headerRowCount()).isEqualTo(1);
        assertThat(block.columnCount()).isEqualTo(2);
        assertThat(block.dataRowCount()).isEqualTo(2);
        assertThat(block.rows().get(0).rowType()).isEqualTo(TableRow.RowType.HEADER);
        assertThat(block.rows().get(1).cells().get(1).valueText()).isEqualTo("100");
    }

    @Test
    void mapsAlignmentFromSeparatorRow() throws Exception {
        String md = """
                | 左 | 中 | 右 |
                |:---|:---:|---:|
                | a | b | c |
                """;

        TableExtractionResult result = extract(md);

        TableBlock block = result.tables().get(0);
        assertThat(block.columns().get(0).align()).isEqualTo("LEFT");
        assertThat(block.columns().get(1).align()).isEqualTo("CENTER");
        assertThat(block.columns().get(2).align()).isEqualTo("RIGHT");
    }

    @Test
    void acceptsRowsWithoutOuterPipes() throws Exception {
        String md = """
                名称 | 数量
                --- | ---
                甲 | 1
                """;

        TableExtractionResult result = extract(md);

        TableBlock block = result.tables().get(0);
        assertThat(block.columnCount()).isEqualTo(2);
        assertThat(block.rows().get(1).cells().get(0).valueText()).isEqualTo("甲");
    }

    @Test
    void unescapesPipesAndKeepsCodeSpans() throws Exception {
        String md = """
                | 表达式 | 说明 |
                |---|---|
                | a \\| b | 管道转义 \\| 保留 |
                | `x | y` | 代码 span 内不切分 |
                """;

        TableExtractionResult result = extract(md);

        TableBlock block = result.tables().get(0);
        assertThat(block.rows().get(1).cells().get(0).valueText()).isEqualTo("a | b");
        assertThat(block.rows().get(2).cells().get(0).valueText()).isEqualTo("`x | y`");
    }

    @Test
    void convertsBrToNewlineAndWarns() throws Exception {
        String md = """
                | 备注 |
                |---|
                | 第一行<br>第二行 |
                """;

        TableExtractionResult result = extract(md);

        TableCell cell = result.tables().get(0).rows().get(1).cells().get(0);
        assertThat(cell.valueText()).contains("\n");
        assertThat(result.tables().get(0).warnings()).contains("HTML_BR");
    }

    @Test
    void ignoresFencedCodeBlocks() throws Exception {
        String md = """
                ```text
                | 假表 | 忽略 |
                |---|---|
                | a | b |
                ```

                | 真表 |
                |---|
                | x |
                """;

        TableExtractionResult result = extract(md);

        assertThat(result.tables()).hasSize(1);
        assertThat(result.tables().get(0).caption()).isEqualTo("表1");
        assertThat(result.tables().get(0).rows().get(1).cells().get(0).valueText())
                .isEqualTo("x");
    }

    @Test
    void extractsTwoTablesInOrder() throws Exception {
        String md = """
                ## 一

                | a |
                |---|
                | 1 |

                ## 二

                | b |
                |---|
                | 2 |
                """;

        TableExtractionResult result = extract(md);

        assertThat(result.tables()).hasSize(2);
        assertThat(result.tables().get(0).caption()).isEqualTo("一");
        assertThat(result.tables().get(1).caption()).isEqualTo("二");
        assertThat(result.tables().get(1).tableIndex()).isEqualTo(1);
    }

    @Test
    void padsAndTruncatesMismatchedColumnsWithWarning() throws Exception {
        String md = """
                | 甲 | 乙 | 丙 |
                |---|---|---|
                | 1 |
                | 1 | 2 | 3 | 4 |
                """;

        TableExtractionResult result = extract(md);

        TableBlock block = result.tables().get(0);
        assertThat(block.columnCount()).isEqualTo(3);
        assertThat(block.rows().get(1).cells()).hasSize(3);
        assertThat(block.rows().get(1).cells().get(1).valueType())
                .isEqualTo(TableCell.CellType.EMPTY);
        assertThat(block.rows().get(2).cells()).hasSize(3);
        assertThat(block.warnings()).contains("COL_MISMATCH");
    }

    @Test
    void headerOnlyOrSeparatorMismatchIsNotATable() throws Exception {
        String md = """
                | 只有表头 |
                |---|

                | a | b |
                |---|
                | 1 | 2 |
                """;

        TableExtractionResult result = extract(md);

        assertThat(result.tables()).as("表头无数据行 / 分隔行列数不一致 → 不算表").isEmpty();
        assertThat(result.status()).isEqualTo(TableExtractionResult.Status.NONE);
    }

    @Test
    void emptyDocumentReturnsNone() throws Exception {
        assertThat(extract("普通段落，没有表。").status())
                .isEqualTo(TableExtractionResult.Status.NONE);
    }

    @Test
    void supportsOnlyMarkdown() {
        assertThat(extractor.supports("md")).isTrue();
        assertThat(extractor.supports("docx")).isFalse();
        assertThat(extractor.version()).isEqualTo("md-1");
    }
}