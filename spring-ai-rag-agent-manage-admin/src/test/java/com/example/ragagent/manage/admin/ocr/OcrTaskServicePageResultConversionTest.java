package com.example.ragagent.manage.admin.ocr;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import com.example.ragagent.manage.admin.ocr.entity.DocumentOcrPage;

/**
 * 落库字段转换守卫：{@link OcrTaskService#toPageRow} 把 markdown 转成
 * {@code document_ocr_page.text/markdown/is_table}。
 *
 * <p>变异实证（3-A）：`is_table` 恒置 false 时 86 个 OCR 测试全绿 —— 说明这条转换此前无断言。
 * 这里直接测转换方法（不依赖 engine 输出字符串），覆盖表格/非表格两条路径与双字段。</p>
 */
class OcrTaskServicePageResultConversionTest {

    private static final OcrPageRenderer.PageImage IMAGE =
            new OcrPageRenderer.PageImage(1, new byte[] {1});

    @Test
    void gfmTableMarkdownSetsTableFlagAndKeepsBothFields() {
        String markdown = "| A | B |\n| --- | --- |\n| 1 | 2 |";

        DocumentOcrPage row = OcrTaskService.toPageRow(
                9L, IMAGE, new OcrPageResult(1, markdown, 5L), "hash");

        assertThat(row.getIsTable()).as("含 GFM 分隔行 → is_table=true").isTrue();
        assertThat(row.getText()).isEqualTo(markdown);
        assertThat(row.getMarkdown()).isEqualTo(markdown);
        assertThat(row.getPageNo()).isEqualTo(1);
        assertThat(row.getContentHash()).isEqualTo("hash");
    }

    @Test
    void plainParagraphMarkdownLeavesTableFlagFalse() {
        String markdown = "## 第 1 页\n\n这是正文。";

        DocumentOcrPage row = OcrTaskService.toPageRow(
                9L, IMAGE, new OcrPageResult(1, markdown, 0L), "hash");

        assertThat(row.getIsTable()).as("纯段落 → is_table=false").isFalse();
        assertThat(row.getText()).isEqualTo(markdown);
        assertThat(row.getMarkdown()).isEqualTo(markdown);
    }
}