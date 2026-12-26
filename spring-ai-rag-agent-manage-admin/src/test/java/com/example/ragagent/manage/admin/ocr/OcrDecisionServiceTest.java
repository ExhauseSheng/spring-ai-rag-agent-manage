package com.example.ragagent.manage.admin.ocr;

import static com.example.ragagent.manage.admin.ocr.OcrPageClassifier.PageQuality.CLEAR_TEXT;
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
 * S39 触发判据：文本层页/扫描页/混合页/force/图片 + A1 §9.2（页面质量、整档升级回退开关）。
 */
class OcrDecisionServiceTest {

    private final OcrDecisionService service = new OcrDecisionService(new OcrProperties());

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

    private static OcrDecisionService withWholeDocRatio(double ratio) {
        OcrProperties props = new OcrProperties();
        props.getDecision().setWholeDocumentRatio(ratio);
        return new OcrDecisionService(props);
    }

    @Test
    void textBudgetExceededFallsBackToParseInsteadOfOcr() throws Exception {
        // S1：超预算不 OCR（也不 400），交既有解析链路；reason 带实际字符数便于运维调阈值
        OcrProperties props = new OcrProperties();
        props.getDecision().setMaxTotalChars(10);
        OcrDecisionService limited = new OcrDecisionService(props);
        byte[] pdf = pdf(2, new boolean[]{true, true});

        OcrDecision d = limited.decide("pdf", pdf, "auto");

        assertThat(d.needOcr()).isFalse();
        assertThat(d.reason()).startsWith("pdf-text-budget-exceeded:totalChars=");
        assertThat(d.reason()).contains("/10");
        assertThat(d.pages()).isEmpty();
        // off 模式同一路径：needOcr=false ⇒ 上传层不会按「扫描件」400
        assertThat(limited.decide("pdf", pdf, "off").needOcr()).isFalse();
    }

    @Test
    void textBudgetUnlimitedWhenConfiguredToZero() throws Exception {
        OcrProperties props = new OcrProperties();
        props.getDecision().setMaxTotalChars(0);
        props.getDecision().setMaxZoneKeyChars(0);

        assertThat(new OcrDecisionService(props)
                .decide("pdf", pdf(2, new boolean[]{true, true}), "auto").needOcr()).isFalse();
    }

    @Test
    void textLayerPdfNeedsNoOcr() throws Exception {
        OcrDecision d = service.decide("pdf", pdf(2, new boolean[]{true, true}), "auto");
        assertThat(d.needOcr()).isFalse();
        assertThat(d.reason()).isEqualTo("text-layer-ok");
    }

    @Test
    void textLayerPagesNeverFlipToOcrUnderNewClassifier() throws Exception {
        // §13 第 2 条零成本回归：现有全文字 fixture 不得有任何一页从 CLEAR_TEXT 变成需 OCR
        OcrDecision d = service.decide("pdf", pdf(3, new boolean[]{true, true, true}), "auto");
        assertThat(d.needOcr()).isFalse();
        assertThat(d.reason()).isEqualTo("text-layer-ok");
        assertThat(d.pageQuality().values()).containsOnly(CLEAR_TEXT);
        assertThat(d.pages()).isEmpty();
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
    void majorityBlankPagesNoLongerEscalateToWholeDocument() throws Exception {
        // A1-a：3 页 2 扫描（> 旧 30%）→ 默认只 OCR 那 2 页，文字页不再白付云费用
        OcrDecision d = service.decide("pdf", pdf(3, new boolean[]{false, false, true}), "auto");
        assertThat(d.needOcr()).isTrue();
        assertThat(d.pages()).containsExactly(1, 2);
        assertThat(d.reason()).isEqualTo("mixed-scan-pages");
    }

    @Test
    void wholeDocumentEscalationCanBeRestoredByConfig() throws Exception {
        // 回退开关：whole-document-ratio=0.3 恢复旧行为（>30% → 整档 OCR）
        OcrDecisionService legacy = withWholeDocRatio(0.3);
        OcrDecision d = legacy.decide("pdf", pdf(3, new boolean[]{false, false, true}), "auto");
        assertThat(d.needOcr()).isTrue();
        assertThat(d.pages()).containsExactly(1, 2, 3);
        assertThat(d.reason()).startsWith("scan(");
    }

    @Test
    void forceOcrsAllPagesEvenWithTextLayer() throws Exception {
        OcrDecision d = service.decide("pdf", pdf(2, new boolean[]{true, true}), "force");
        assertThat(d.needOcr()).isTrue();
        assertThat(d.pages()).containsExactly(1, 2);
    }

    @Test
    void forceStillComputesPageQualityForFidelityCheck() throws Exception {
        // force 的 pageQuality 决定文字层能否当保真标准答案（§5）
        OcrDecision d = service.decide("pdf", pdf(2, new boolean[]{true, false}), "force");
        assertThat(d.pageQuality()).containsEntry(1, CLEAR_TEXT);
        assertThat(d.pageQuality()).containsEntry(2, OcrPageClassifier.PageQuality.NO_TEXT);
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