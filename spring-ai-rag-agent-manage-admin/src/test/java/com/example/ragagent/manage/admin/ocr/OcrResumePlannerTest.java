package com.example.ragagent.manage.admin.ocr;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import com.example.ragagent.manage.admin.ocr.entity.DocumentOcrPage;

/** B3 断点续跑纯决策：复用判等 / 缺口优先起点 / 失败页清单。 */
class OcrResumePlannerTest {

    private static DocumentOcrPage page(int pageNo, String hash, String text) {
        DocumentOcrPage row = new DocumentOcrPage();
        row.setPageNo(pageNo);
        row.setContentHash(hash);
        row.setText(text);
        row.setMarkdown(text);
        row.setIsTable(Boolean.FALSE);
        return row;
    }

    @Test
    void reusableOnlyWhenHashMatchesAndContentPresent() {
        DocumentOcrPage row = page(1, "h1", "内容");
        assertThat(OcrResumePlanner.isReusable(row, "h1")).isTrue();
        assertThat(OcrResumePlanner.isReusable(row, "h2")).as("指纹不同必须重跑").isFalse();
        assertThat(OcrResumePlanner.isReusable(null, "h1")).isFalse();
        DocumentOcrPage noText = page(1, "h1", null);
        assertThat(OcrResumePlanner.isReusable(noText, "h1"))
                .as("空内容不能当已完成页复用").isFalse();
    }

    @Test
    void startsAtFirstNonReusablePageWithoutGap() {
        List<Integer> pages = List.of(1, 2, 3, 4, 5);
        assertThat(OcrResumePlanner.firstPendingIndex(pages, Set.of(1, 2, 3)))
                .isEqualTo(3); // 前 3 页已完成 → 从第 4 页（下标 3）开始
    }

    @Test
    void startsAtGapInsteadOfMaxPlusOne() {
        // 第 3 页失败、4/5 已成功：不能从 6 开始，必须回到缺口 3
        List<Integer> pages = List.of(1, 2, 3, 4, 5);
        assertThat(OcrResumePlanner.firstPendingIndex(pages, Set.of(1, 2, 4, 5)))
                .isEqualTo(2);
    }

    @Test
    void allReusableMeansNoSidecarCall() {
        List<Integer> pages = List.of(1, 2, 3);
        assertThat(OcrResumePlanner.firstPendingIndex(pages, Set.of(1, 2, 3)))
                .isEqualTo(pages.size());
    }

    @Test
    void missingPagesAreOrderedByExpectedSequence() {
        List<Integer> missing = OcrResumePlanner.missingPages(
                List.of(1, 2, 3, 4, 5), Set.of(1, 2, 4, 5));
        assertThat(missing).containsExactly(3);
    }

    @Test
    void byPageIndexesRowsAndSkipsNulls() {
        Map<Integer, DocumentOcrPage> map = OcrResumePlanner.byPage(
                java.util.Arrays.asList(page(1, "a", "x"), null, page(2, "b", "y")));
        assertThat(map).containsOnlyKeys(1, 2);
        assertThat(map.get(2).getContentHash()).isEqualTo("b");
    }
}