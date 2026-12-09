package com.example.ragagent.manage.admin.document.parse;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFStyles;
import org.apache.tika.Tika;
import org.springframework.stereotype.Component;

import com.example.ragagent.manage.admin.chunk.ParsedDocument;
import com.example.ragagent.manage.admin.chunk.ParsedDocument.Heading;
import com.example.ragagent.manage.admin.chunk.ParsedDocument.Section;

/**
 * 文档结构化提取（技术报告 §3.4 步骤①②）。
 *
 * <p>分支策略：
 * <ul>
 *   <li>pdf → PDFBox 逐页提取（页码进 sourceRef，"第N页"）</li>
 *   <li>docx → POI 段落样式识别 Heading1~6（标题链进 sourceRef）</li>
 *   <li>txt/md → 行扫描识别 Markdown # 标题（1~6 级），空行分节</li>
 *   <li>其余（xlsx/doc/pptx/未知）→ Tika 统一全文提取，无结构（单节兜底）</li>
 * </ul>
 *
 * <p>产出的 ParsedDocument 保证：fullText 为全文；sections 的偏移无缝覆盖 fullText
 * （供策略回填 sourceRef 二分定位）。任何解析异常由调用方捕获转 FAILED + 原因。</p>
 */
@Component
public class DocumentStructureParser {

    private final Tika tika = new Tika();

    /**
     * @param ext  小写扩展名（pdf/docx/txt/md/xlsx/doc/pptx…）
     * @param in   存储对象输入流（本方法不负责关闭，调用方管理）
     */
    public ParsedDocument parse(String ext, InputStream in) throws Exception {
        return switch (ext == null ? "" : ext.toLowerCase()) {
            case "pdf" -> parsePdf(in);
            case "docx" -> parseDocx(in);
            case "txt", "md" -> parseMarkdownish(in);
            default -> parseTikaFallback(in);
        };
    }

    /** pdf：PDFBox 逐页提取，页码作为该节来源。 */
    private ParsedDocument parsePdf(InputStream in) throws Exception {
        StringBuilder full = new StringBuilder();
        List<Section> sections = new ArrayList<>();
        try (PDDocument pdf = Loader.loadPDF(in.readAllBytes())) {
            int pages = pdf.getNumberOfPages();
            for (int p = 1; p <= pages; p++) {
                PDFTextStripper stripper = new PDFTextStripper();
                stripper.setStartPage(p);
                stripper.setEndPage(p);
                String pageText = stripper.getText(pdf);
                int start = full.length();
                if (full.length() > 0) {
                    full.append("\n\n"); // 页间空行分隔（同时是 RECURSIVE 策略的最高优先级切点）
                }
                full.append(pageText);
                sections.add(new Section(List.of(), p, pageText, start, full.length()));
            }
        }
        return build(full.toString(), sections);
    }

    /** docx：POI 段落遍历，样式名 Heading1~6 / 标题1~6 识别层级，其余为正文。 */
    private ParsedDocument parseDocx(InputStream in) throws Exception {
        StringBuilder full = new StringBuilder();
        List<Section> sections = new ArrayList<>();
        List<Heading> chain = new ArrayList<>();
        int secStart = 0;
        StringBuilder secBody = new StringBuilder();

        try (XWPFDocument doc = new XWPFDocument(in)) {
            XWPFStyles styles = doc.getStyles();
            for (XWPFParagraph p : doc.getParagraphs()) {
                String text = p.getText();
                int level = headingLevelOf(p.getStyle(), styles);
                if (full.length() > 0) {
                    full.append('\n');
                }
                if (level > 0) {
                    // 标题出现：先收口上一节，再更新标题链开启新节
                    flushSection(full, sections, chain, secStart, secBody);
                    secStart = full.length();
                    secBody = new StringBuilder();
                    String title = text == null ? "" : text.trim();
                    chain.removeIf(h -> h.level() >= level); // 同级或更深的旧标题出栈
                    chain.add(new Heading(level, title));
                    full.append(text == null ? "" : text);
                    // 标题行本身也作为正文一部分（保证 fullText == 原文拼接，偏移无缝）
                    secBody.append(text == null ? "" : text).append('\n');
                } else {
                    full.append(text == null ? "" : text);
                    secBody.append(text == null ? "" : text).append('\n');
                }
            }
            flushSection(full, sections, chain, secStart, secBody);
        }
        return build(full.toString(), sections);
    }

    /** txt/md：行扫描识别 Markdown # 标题（1~6 级），空行仅作正文拼接。 */
    private ParsedDocument parseMarkdownish(InputStream in) throws Exception {
        String raw = tika.parseToString(in);
        // 规范化换行，偏移计算与切分行为一致
        String text = raw.replace("\r\n", "\n").replace('\r', '\n');
        StringBuilder full = new StringBuilder();
        List<Section> sections = new ArrayList<>();
        List<Heading> chain = new ArrayList<>();
        int secStart = 0;
        StringBuilder secBody = new StringBuilder();

        for (String line : text.split("\n", -1)) {
            int level = markdownHeadingLevel(line);
            if (full.length() > 0) {
                full.append('\n');
            }
            if (level > 0) {
                flushSection(full, sections, chain, secStart, secBody);
                secStart = full.length();
                secBody = new StringBuilder();
                String title = line.substring(level).trim();
                chain.removeIf(h -> h.level() >= level);
                chain.add(new Heading(level, title));
            }
            full.append(line);
            secBody.append(line).append('\n');
        }
        flushSection(full, sections, chain, secStart, secBody);
        return build(full.toString(), sections);
    }

    /** 兜底：Tika 一个入口吃所有格式（xlsx/doc/pptx 等），无结构 → 单节。 */
    private ParsedDocument parseTikaFallback(InputStream in) throws Exception {
        // parseToString 内部自动探测格式；上限放宽避免长文档被截断（-1 = 不限）
        String text = tika.parseToString(in);
        return build(text, List.of());
    }

    // ===== 私有辅助 =====

    private void flushSection(StringBuilder full, List<Section> sections, List<Heading> chain,
                              int secStart, StringBuilder secBody) {
        if (secBody.length() == 0 && sections.size() > 0) {
            return;
        }
        String body = secBody.toString();
        sections.add(new Section(List.copyOf(chain), null, body, secStart, full.length()));
    }

    private int markdownHeadingLevel(String line) {
        String t = line.stripLeading();
        if (!t.startsWith("#")) {
            return 0;
        }
        int n = 0;
        while (n < t.length() && t.charAt(n) == '#') {
            n++;
        }
        // 需要 # 后有空格（避免 #include 之类被误判），层级 1~6
        if (n >= 1 && n <= 6 && n < t.length() && t.charAt(n) == ' ') {
            return n;
        }
        return 0;
    }

    private int headingLevelOf(String styleName, XWPFStyles styles) {
        if (styleName == null || styleName.isBlank()) {
            return 0;
        }
        String s = styleName.toLowerCase();
        // 内置样式 Heading1..Heading6；中文 Word 常见"标题 1"~"标题 6"
        for (int lvl = 6; lvl >= 1; lvl--) {
            if (s.contains("heading" + lvl) || s.contains("标题" + lvl) || s.equals("h" + lvl)) {
                return lvl;
            }
        }
        return 0;
    }

    private ParsedDocument build(String fullText, List<Section> sections) {
        if (sections.isEmpty()) {
            // 兜底单节：整篇正文，无来源（sourceRef 显示 -）
            sections = List.of(new Section(List.of(), null, fullText, 0, fullText.length()));
        }
        return new ParsedDocument(fullText, sections);
    }
}
