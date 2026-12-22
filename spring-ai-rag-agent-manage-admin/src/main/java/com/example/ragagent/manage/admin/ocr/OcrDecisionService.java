package com.example.ragagent.manage.admin.ocr;

import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.springframework.stereotype.Component;

/**
 * 判断上传文件是否需要 OCR（S39 §1）。
 *
 * <p>图片扩展名 → 必 OCR；PDF 用 PDFBox 逐页抽文本层：
 * 每页字符数 &lt; 50 视为缺文本页；缺文本页占比 &gt; 30% → 整档 OCR，否则只 OCR 这些页。
 * `force` = 整档 OCR；`off` 由上传层在命中 needOcr 时拒绝（不生成 0 chunk 空文档）。</p>
 */
@Component
public class OcrDecisionService {

    static final int MIN_PAGE_CHARS = 50;
    static final double WHOLE_DOC_RATIO = 0.30;

    private static final Set<String> IMAGE_EXT =
            Set.of("png", "jpg", "jpeg", "tif", "tiff", "bmp", "webp");

    public OcrDecision decide(String ext, byte[] bytes, String mode) {
        String e = ext == null ? "" : ext.toLowerCase();
        boolean force = "force".equalsIgnoreCase(mode);
        if (IMAGE_EXT.contains(e)) {
            return new OcrDecision(true, List.of(1), 1, "image");
        }
        if (!"pdf".equals(e)) {
            return new OcrDecision(false, List.of(), 0, "not-ocr-format");
        }
        List<Integer> needPages = new ArrayList<>();
        int total;
        try (PDDocument pdf = Loader.loadPDF(bytes)) {
            total = pdf.getNumberOfPages();
            for (int p = 1; p <= total; p++) {
                PDFTextStripper stripper = new PDFTextStripper();
                stripper.setStartPage(p);
                stripper.setEndPage(p);
                String text = stripper.getText(pdf);
                int chars = text == null ? 0 : text.replaceAll("\\s", "").length();
                if (chars < MIN_PAGE_CHARS) {
                    needPages.add(p);
                }
            }
        } catch (Exception ex) {
            // 损坏 PDF 交给既有解析链路落 FAILED（不在此处吞成“无需 OCR”）
            return new OcrDecision(false, List.of(), 0, "pdf-parse-error:" + ex.getMessage());
        }
        if (force) {
            List<Integer> all = new ArrayList<>(total);
            for (int p = 1; p <= total; p++) {
                all.add(p);
            }
            return new OcrDecision(true, all, total, "force");
        }
        if (needPages.isEmpty()) {
            return new OcrDecision(false, List.of(), total, "text-layer-ok");
        }
        boolean whole = needPages.size() > Math.ceil(total * WHOLE_DOC_RATIO);
        if (whole) {
            List<Integer> all = new ArrayList<>(total);
            for (int p = 1; p <= total; p++) {
                all.add(p);
            }
            return new OcrDecision(true, all, total,
                    "scan(" + needPages.size() + "/" + total + ")");
        }
        return new OcrDecision(true, needPages, total, "mixed-scan-pages");
    }

    public static boolean isImage(String ext) {
        return ext != null && IMAGE_EXT.contains(ext.toLowerCase());
    }

    /** 测试/回退用：从字节流判断（避免调用方重复拼 InputStream）。 */
    OcrDecision decideStream(String ext, ByteArrayInputStream bytes, String mode) {
        return decide(ext, bytes.readAllBytes(), mode);
    }
}