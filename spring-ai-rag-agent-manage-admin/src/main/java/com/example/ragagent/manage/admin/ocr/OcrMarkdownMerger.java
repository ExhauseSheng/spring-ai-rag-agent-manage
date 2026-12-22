package com.example.ragagent.manage.admin.ocr;

import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.springframework.stereotype.Component;

import com.example.ragagent.manage.admin.chunk.ParsedDocument;

/**
 * 把逐页 OCR 结果与 PDF 文本层合并成 {@link ParsedDocument}（S39 §4）。
 *
 * <p>OCR 页用 sidecar 返回的 Markdown（表格保持 GFM，`sourceRef=第N页·表格`）；
 * 非 OCR 页（混合 PDF）保留文本层。全空页不产 section，避免空分段。</p>
 */
@Component
public class OcrMarkdownMerger {

    public ParsedDocument assemble(String ext, byte[] bytes, int totalPages,
                                   List<Integer> ocrPages,
                                   Map<Integer, OcrSidecarClient.PageResult> results) throws Exception {
        StringBuilder full = new StringBuilder();
        List<ParsedDocument.Section> sections = new ArrayList<>();
        boolean pdf = "pdf".equalsIgnoreCase(ext);
        try (PDDocument pdfDoc = pdf ? Loader.loadPDF(bytes) : null) {
            for (int page = 1; page <= totalPages; page++) {
                String text = null;
                boolean table = false;
                OcrSidecarClient.PageResult result = results.get(page);
                if (result != null) {
                    text = result.markdown() != null && !result.markdown().isBlank()
                            ? result.markdown() : result.text();
                    table = result.table();
                } else if (pdfDoc != null) {
                    PDFTextStripper stripper = new PDFTextStripper();
                    stripper.setStartPage(page);
                    stripper.setEndPage(page);
                    text = stripper.getText(pdfDoc);
                }
                if (text == null || text.isBlank()) {
                    continue;
                }
                int start = full.length();
                if (full.length() > 0) {
                    full.append("\n\n");
                }
                String cleaned = text.strip();
                full.append(cleaned);
                List<ParsedDocument.Heading> headings = table
                        ? List.of(new ParsedDocument.Heading(1, "第" + page + "页·表格"))
                        : List.of();
                sections.add(new ParsedDocument.Section(headings, page, cleaned,
                        start, full.length()));
            }
        }
        return new ParsedDocument(full.toString(), sections);
    }
}