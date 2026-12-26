package com.example.ragagent.manage.admin.ocr;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/**
 * 批 3-A 缺口守卫：{@link OcrTaskService#toPageResult} 的 markdown → 落库字段转换。
 *
 * <p>变异实证：把 `is_table` 恒置 false，86 个 OCR 测试全绿——说明这条转换此前无断言。
 * 这里直接测转换方法（不依赖 engine 输出的 markdown 字符串断言），覆盖表格/非表格两条路径
 * 以及 text/markdown 双字段。</p>
 */
class OcrTaskServicePageResultConversionTest {

    @Test
    void gfmTableMarkdownSetsTableFlagAndKeepsBothFields() {
        String markdown = "| A | B |\n| --- | --- |\n| 1 | 2 |";

        OcrSidecarClient.PageResult result =
                OcrTaskService.toPageResult(new OcrPageResult(1, markdown, 5L));

        assertThat(result.table()).as("含 GFM 分隔行 → is_table=true").isTrue();
        assertThat(result.text()).isEqualTo(markdown);
        assertThat(result.markdown()).isEqualTo(markdown);
    }

    @Test
    void plainParagraphMarkdownLeavesTableFlagFalse() {
        String markdown = "## 第 1 页\n\n这是正文。";

        OcrSidecarClient.PageResult result =
                OcrTaskService.toPageResult(new OcrPageResult(2, markdown, 0L));

        assertThat(result.table()).as("纯段落 → is_table=false").isFalse();
        assertThat(result.text()).isEqualTo(markdown);
        assertThat(result.markdown()).isEqualTo(markdown);
    }
}