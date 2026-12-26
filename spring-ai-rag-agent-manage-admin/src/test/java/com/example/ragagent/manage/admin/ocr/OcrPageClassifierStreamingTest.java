package com.example.ragagent.manage.admin.ocr;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static com.example.ragagent.manage.admin.ocr.OcrPageClassifier.PageQuality.CLEAR_TEXT;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * S1：流式摘要（只留每页摘要，不留正文）+ 双预算护栏。
 *
 * <p>形状本身即证据：{@link OcrPageClassifier.PageSummary} 没有正文字段（编译期），
 * 这里再断言 2000 页只留 ≤6 个 zone key/页、页数与摘要数一致、预算超限抛专用异常。</p>
 */
class OcrPageClassifierStreamingTest {

    private static OcrProperties.Decision cfg() {
        return new OcrProperties().getDecision();
    }

    /**
     * 每页唯一的非数字标记：正文只差页码时会被 normalizeLine 折成同一个 key（整页变样板行，
     * strippedLines 归 0），那样就测不出「页眉被识别」——这里让正文真正互不相同。
     */
    private static String tag(int page) {
        StringBuilder sb = new StringBuilder(3);
        int value = page;
        for (int i = 0; i < 3; i++) {
            sb.append((char) ('A' + value % 26));
            value /= 26;
        }
        return sb.toString();
    }

    private static String bodyText(int page) {
        return "正文" + tag(page) + "第" + page + "页"
                + "内容完整且足够长的具体段落文字描述".repeat(20);
    }

    private static byte[] pdfWithLines(int pages, List<String> linesPerPage) throws Exception {
        try (PDDocument doc = new PDDocument()) {
            for (int i = 0; i < pages; i++) {
                PDPage page = new PDPage();
                doc.addPage(page);
                try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
                    cs.beginText();
                    cs.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 10);
                    cs.setLeading(14f);
                    cs.newLineAtOffset(50, 750);
                    for (String line : linesPerPage) {
                        cs.showText(line);
                        cs.newLine();
                    }
                    cs.endText();
                }
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            doc.save(out);
            return out.toByteArray();
        }
    }

    @Test
    @Timeout(60)
    void twoThousandPagesKeepOnlySummariesAndClassifyAllAsClearText() {
        String header = "本文件为内部资料严禁外传".repeat(3);
        List<OcrPageClassifier.PageSummary> summaries = new ArrayList<>(2000);
        for (int page = 1; page <= 2000; page++) {
            summaries.add(OcrPageClassifier.summarize(page, header + "\n" + bodyText(page), false));
        }

        Map<Integer, OcrPageClassifier.PageStat> stats = OcrPageClassifier.analyze(summaries, cfg());

        assertThat(stats).hasSize(2000);
        assertThat(stats.values()).extracting(OcrPageClassifier.PageStat::quality)
                .containsOnly(CLEAR_TEXT);
        assertThat(stats.values()).extracting(OcrPageClassifier.PageStat::strippedLines)
                .as("跨页重复页眉被识别出来（只进日志）").containsOnly(1);
        assertThat(OcrPageClassifier.suspiciousShort(stats)).as("600 字正常页不该进可疑短页")
                .isEmpty();
        assertThat(summaries).allSatisfy(s -> assertThat(s.zoneKeys()).hasSizeLessThanOrEqualTo(6));
    }

    @Test
    @Timeout(60)
    void extractionKeepsOnlyZoneKeysForRealPdf() throws Exception {
        byte[] pdf = pdfWithLines(120, List.of("INTERNAL USE ONLY", "line A", "line B",
                "line C", "line D", "line E", "line F", "line G", "line H", "page footer"));

        List<OcrPageClassifier.PageSummary> summaries =
                OcrPageClassifier.extractPdf(pdf, cfg());

        assertThat(summaries).hasSize(120);
        assertThat(summaries).extracting(OcrPageClassifier.PageSummary::pageNo)
                .containsExactlyElementsOf(java.util.stream.IntStream.rangeClosed(1, 120)
                        .boxed().toList());
        assertThat(summaries).allSatisfy(s -> {
            assertThat(s.extractionFailed()).isFalse();
            assertThat(s.nonEmptyLines()).isEqualTo(10);
            assertThat(s.zoneKeys()).as("首 3 + 尾 3，body 不留全文").hasSize(6);
            assertThat(s.zoneKeys()).allSatisfy(key -> assertThat(key).hasSizeLessThanOrEqualTo(60));
        });
    }

    @Test
    @Timeout(60)
    void totalCharsBudgetStopsExtractionWithDedicatedException() throws Exception {
        byte[] pdf = pdfWithLines(2, List.of("A".repeat(60)));
        OcrProperties.Decision cfg = cfg();
        cfg.setMaxTotalChars(50);

        assertThatThrownBy(() -> OcrPageClassifier.extractPdf(pdf, cfg))
                .isInstanceOfSatisfying(OcrPageClassifier.BudgetExceededException.class, e -> {
                    assertThat(e.kind()).isEqualTo("totalChars");
                    assertThat(e.chars()).isGreaterThan(50L);
                    assertThat(e.limit()).isEqualTo(50L);
                });
    }

    @Test
    @Timeout(60)
    void zoneKeyCharsBudgetIsSeparatelyEnforced() throws Exception {
        byte[] pdf = pdfWithLines(1, List.of("A".repeat(60)));
        OcrProperties.Decision cfg = cfg();
        cfg.setMaxZoneKeyChars(10);

        assertThatThrownBy(() -> OcrPageClassifier.extractPdf(pdf, cfg))
                .isInstanceOfSatisfying(OcrPageClassifier.BudgetExceededException.class, e -> {
                    assertThat(e.kind()).isEqualTo("zoneKeyChars");
                    assertThat(e.chars()).isGreaterThan(10L);
                    assertThat(e.limit()).isEqualTo(10L);
                });
    }

    @Test
    @Timeout(60)
    void budgetsAtOrBelowZeroMeanUnlimited() throws Exception {
        byte[] pdf = pdfWithLines(3, List.of("A".repeat(60)));
        OcrProperties.Decision cfg = cfg();
        cfg.setMaxTotalChars(0);
        cfg.setMaxZoneKeyChars(0);

        assertThat(OcrPageClassifier.extractPdf(pdf, cfg)).hasSize(3);
    }
}