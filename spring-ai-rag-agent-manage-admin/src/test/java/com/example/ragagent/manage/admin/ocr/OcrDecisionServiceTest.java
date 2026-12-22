package com.example.ragagent.manage.admin.ocr;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.util.List;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.junit.jupiter.api.Test;

/**
 * S39 触发判据：文本层页/扫描页/混合页/force/图片。
 */
class OcrDecisionServiceTest {

    private final OcrDecisionService service = new OcrDecisionService();

    private static byte[] pdf(int pages, boolean[] hasText) throws Exception {
        try (PDDocument doc = new PDDocument()) {
            for (int i = 0; i < pages; i++) {
                PDPage page = new PDPage();
                doc.addPage(page);
                if (hasText[i]) {
                    try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
                        cs.beginText();
                        cs.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
                        cs.newLineAtOffset(50, 700);
                        cs.showText("A".repeat(60));
                        cs.endText();
                    }
                }
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            doc.save(out);
            return out.toByteArray();
        }
    }

    @Test
    void textLayerPdfNeedsNoOcr() throws Exception {
        OcrDecision d = service.decide("pdf", pdf(2, new boolean[]{true, true}), "auto");
        assertThat(d.needOcr()).isFalse();
        assertThat(d.reason()).isEqualTo("text-layer-ok");
    }

    @Test
    void scanPdfNeedsWholeDocumentOcr() throws Exception {
        OcrDecision d = service.decide("pdf", pdf(3, new boolean[]{false, false, false}), "auto");
        assertThat(d.needOcr()).isTrue();
        assertThat(d.pages()).containsExactly(1, 2, 3);
        assertThat(d.totalPages()).isEqualTo(3);
    }

    @Test
    void minorityBlankPagesAreMixedOcr() throws Exception {
        // 4 页中 1 页无文本（25% ≤30%）→ 只 OCR 第 2 页
        OcrDecision d = service.decide("pdf", pdf(4,
                new boolean[]{true, false, true, true}), "auto");
        assertThat(d.needOcr()).isTrue();
        assertThat(d.pages()).containsExactly(2);
        assertThat(d.reason()).isEqualTo("mixed-scan-pages");
    }

    @Test
    void forceOcrsAllPagesEvenWithTextLayer() throws Exception {
        OcrDecision d = service.decide("pdf", pdf(2, new boolean[]{true, true}), "force");
        assertThat(d.needOcr()).isTrue();
        assertThat(d.pages()).containsExactly(1, 2);
    }

    @Test
    void imageAlwaysNeedsOcr() {
        OcrDecision d = service.decide("PNG", new byte[]{1}, "auto");
        assertThat(d.needOcr()).isTrue();
        assertThat(d.pages()).containsExactly(1);
        assertThat(d.totalPages()).isEqualTo(1);
    }

    @Test
    void corruptPdfDoesNotMasqueradeAsNoOcr() {
        OcrDecision d = service.decide("pdf", new byte[]{1, 2, 3}, "auto");
        assertThat(d.needOcr()).isFalse();
        assertThat(d.reason()).startsWith("pdf-parse-error");
    }

    @Test
    void nonOcrFormatIsUnchanged() {
        OcrDecision d = service.decide("docx", new byte[]{1}, "auto");
        assertThat(d.needOcr()).isFalse();
        assertThat(d.pages()).isEqualTo(List.of());
    }
}