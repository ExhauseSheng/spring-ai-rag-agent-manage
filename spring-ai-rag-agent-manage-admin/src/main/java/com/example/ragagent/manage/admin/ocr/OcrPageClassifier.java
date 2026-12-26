package com.example.ragagent.manage.admin.ocr;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;

/**
 * 页级文字层抽取 + 分类（A1 §2.1）：决定哪些页可以「直取文字层」、哪些页必须送云 OCR。
 *
 * <p><b>三档</b>（每页一档，纯函数）：
 * <ul>
 *   <li>{@code CLEAR_TEXT} —— 直取文字层，不调云 OCR；</li>
 *   <li>{@code NO_TEXT} —— 无有效正文（抽取异常 / 空白 / 非空白字符 &lt; min-content-chars /
 *       字母+数字 &lt; min-alnum-chars）；</li>
 *   <li>{@code NOISY_TEXT} —— 有字但不可信（U+FFFD、PUA U+E000–U+F8FF、非法控制字符占比
 *       超阈值）。噪声页<b>不得</b>被当作保真复核的标准答案（见 OcrTaskService）。</li>
 * </ul></p>
 *
 * <p><b>判定只看原始页文本</b>：{@code nonBlankChars / alnumChars / garbledRatio} 全部按整页原文统计
 * ——「非空白字符 ≥ 50」与旧判定逐字一致，重复页眉不会把够用的文字层页翻成 OCR（§13 第 2 条 /
 * 深审 §1 P1）。</p>
 *
 * <p><b>页眉页脚识别只用于观测</b>：只看每页前 {@value #HEADER_FOOTER_LINES} /
 * 后 {@value #HEADER_FOOTER_LINES} 个非空行，行内容归一化（折叠空白、数字→{@code #}）后
 * 出现在 ≥ {@code boilerplate-min-pages} 且 ≥ {@code boilerplate-min-page-ratio × 总页数}
 * 的页 → 记为样板行。<b>只统计页眉页脚区</b>，正文中间重复的行（表单标签）不算；
 * 结果只落 {@link PageStat#strippedLines()} 日志字段，<b>绝不改变 quality</b>。
 * 整页都是样板行时记 0（这页只有页眉，交给 min-content 与「可疑短页」日志暴露）。</p>
 *
 * <p>本类不调模型、不写库、不落账；阈值全部来自 {@code app.ocr.decision.*}。</p>
 */
public final class OcrPageClassifier {

    /** 页级质量（每页一档）。 */
    public enum PageQuality {
        CLEAR_TEXT,
        NO_TEXT,
        NOISY_TEXT
    }

    /** 单页文字层。{@code extractionFailed}=该页抽取抛异常（只影响这一页）。 */
    public record PageText(int pageNo, String text, boolean extractionFailed) {
        public PageText {
            text = text == null ? "" : text;
        }
    }

    /** 单页判定明细（只进日志，不进决策）。 */
    record PageStat(int pageNo, PageQuality quality, int nonBlankChars, int alnumChars,
                    double garbledRatio, int nonEmptyLines, int strippedLines) {
    }

    /** 页眉页脚采样：每页首/尾各取多少个非空行。 */
    static final int HEADER_FOOTER_LINES = 3;
    /** 「可疑短页」观测阈值（§2.2）：只打日志，不改决策。 */
    static final int SUSPICIOUS_SHORT_CHARS = 150;
    static final int SUSPICIOUS_SHORT_LINES = 3;

    /**
     * 逐页抽取 PDF 文字层。整档 {@code Loader.loadPDF} 失败向上抛（调用方落
     * {@code pdf-parse-error}，不送云 OCR）；单页抽取异常只标记该页。
     */
    static List<PageText> extractPdf(byte[] bytes) throws Exception {
        try (PDDocument pdf = Loader.loadPDF(bytes)) {
            int total = pdf.getNumberOfPages();
            List<PageText> out = new ArrayList<>(total);
            for (int p = 1; p <= total; p++) {
                try {
                    PDFTextStripper stripper = new PDFTextStripper();
                    stripper.setStartPage(p);
                    stripper.setEndPage(p);
                    out.add(new PageText(p, stripper.getText(pdf), false));
                } catch (Exception e) {
                    // 单页抽不出 ≠ 整档读不了：这一页本来就没文字可用 → 交给 OCR
                    out.add(new PageText(p, "", true));
                }
            }
            return out;
        }
    }

    /** 页号 → 质量（按页序，未分类页不出现）。 */
    static Map<Integer, PageQuality> classify(List<PageText> pages, OcrProperties.Decision cfg) {
        Map<Integer, PageQuality> out = new LinkedHashMap<>();
        analyze(pages, cfg).forEach((pageNo, stat) -> out.put(pageNo, stat.quality()));
        return out;
    }

    /** 页号 → 判定明细（日志用；单一来源给 classify 复用，避免判定两遍口径漂移）。 */
    static Map<Integer, PageStat> analyze(List<PageText> pages, OcrProperties.Decision cfg) {
        Map<Integer, PageStat> out = new LinkedHashMap<>();
        if (pages == null || pages.isEmpty()) {
            return out;
        }
        Map<Integer, List<String>> linesByPage = new LinkedHashMap<>();
        for (PageText page : pages) {
            linesByPage.put(page.pageNo(),
                    page.extractionFailed() ? List.of() : splitLines(page.text()));
        }
        Set<String> boilerplate = boilerplateKeys(linesByPage, cfg);
        int minContent = Math.max(1, cfg.getMinContentChars());
        int minAlnum = Math.max(1, cfg.getMinAlnumChars());
        for (PageText page : pages) {
            if (page.extractionFailed()) {
                out.put(page.pageNo(),
                        new PageStat(page.pageNo(), PageQuality.NO_TEXT, 0, 0, 0.0, 0, 0));
                continue;
            }
            List<String> lines = linesByPage.get(page.pageNo());
            // 判定一律用**原始页文本**（§13 第 2 条「非空白字符 ≥ 50 与今天完全一致」）：
            // 剥离只进日志。若用剥离后的正文判，重复页眉 + 短正文页会从 CLEAR 翻成 OCR，
            // 方向是白花钱、还可能把精确的数字文字层换成模型转录（深审 §1 P1）。
            String raw = page.text();
            int nonBlank = contentChars(raw);
            int alnum = alnumChars(raw);
            double garbled = garbledRatio(raw);
            PageQuality quality;
            if (nonBlank == 0 || alnum < minAlnum) {
                quality = PageQuality.NO_TEXT;
            } else if (nonBlank < minContent) {
                quality = PageQuality.NO_TEXT;
            } else if (garbled > cfg.getGarbledRatioMax()) {
                quality = PageQuality.NOISY_TEXT;
            } else {
                quality = PageQuality.CLEAR_TEXT;
            }
            out.put(page.pageNo(), new PageStat(page.pageNo(), quality, nonBlank, alnum, garbled,
                    countNonEmpty(lines), strippableLines(lines, boilerplate)));
        }
        return out;
    }

    /** 「可疑短页」（§2.2）：CLEAR_TEXT 但有效字符偏少且行数很少 —— 只打日志，不改决策。 */
    static List<Integer> suspiciousShort(Map<Integer, PageStat> stats) {
        List<Integer> out = new ArrayList<>();
        if (stats == null) {
            return out;
        }
        for (PageStat stat : stats.values()) {
            if (stat.quality() == PageQuality.CLEAR_TEXT
                    && stat.nonBlankChars() < SUSPICIOUS_SHORT_CHARS
                    && stat.nonEmptyLines() <= SUSPICIOUS_SHORT_LINES) {
                out.add(stat.pageNo());
            }
        }
        return out;
    }

    /** 行内容归一化：折叠空白 + 数字→{@code #}（让「第 3 页 / 第 4 页」归为同一样板行）。 */
    static String normalizeLine(String line) {
        if (line == null) {
            return "";
        }
        return line.replaceAll("\\d+", "#").replaceAll("\\s+", " ").strip();
    }

    /** 非空白字符数（与旧判定完全一致：{@code replaceAll("\\s","").length()}）。 */
    static int contentChars(String text) {
        return text == null ? 0 : text.replaceAll("\\s", "").length();
    }

    /** 字母 + 数字字符数（CJK 汉字算字母；按 codePoint 计，含补充平面 𠀀 等代理对字符）。 */
    static int alnumChars(String text) {
        if (text == null) {
            return 0;
        }
        int n = 0;
        for (int i = 0; i < text.length(); ) {
            int codePoint = text.codePointAt(i);
            if (Character.isLetterOrDigit(codePoint)) {
                n++;
            }
            i += Character.charCount(codePoint);
        }
        return n;
    }

    /** 不可信字符占比：U+FFFD + PUA（U+E000–U+F8FF）+ 非 {@code \n\t\r} 的控制字符。 */
    static double garbledRatio(String text) {
        if (text == null || text.isEmpty()) {
            return 0.0;
        }
        int total = 0;
        int bad = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (Character.isWhitespace(c)) {
                continue;
            }
            total++;
            if (c == '\uFFFD' || (c >= '\uE000' && c <= '\uF8FF') || isIllegalControl(c)) {
                bad++;
            }
        }
        return total == 0 ? 0.0 : (double) bad / total;
    }

    private static boolean isIllegalControl(char c) {
        return (c < 0x20 || (c >= 0x7F && c <= 0x9F)) && c != '\n' && c != '\t' && c != '\r';
    }

    private static List<String> splitLines(String text) {
        return List.of(text.split("\\R", -1));
    }

    /** 页眉页脚区：前 N 个非空行 + 后 N 个非空行（行下标，升序）。 */
    private static Set<Integer> headerFooterIndices(List<String> lines) {
        List<Integer> nonEmpty = new ArrayList<>();
        for (int i = 0; i < lines.size(); i++) {
            if (!lines.get(i).isBlank()) {
                nonEmpty.add(i);
            }
        }
        Set<Integer> out = new TreeSet<>();
        for (int i = 0; i < Math.min(HEADER_FOOTER_LINES, nonEmpty.size()); i++) {
            out.add(nonEmpty.get(i));
        }
        for (int i = Math.max(0, nonEmpty.size() - HEADER_FOOTER_LINES); i < nonEmpty.size(); i++) {
            out.add(nonEmpty.get(i));
        }
        return out;
    }

    /** 出现在足够多页的页眉/页脚区里的归一化行 → 样板行。 */
    private static Set<String> boilerplateKeys(Map<Integer, List<String>> linesByPage,
                                               OcrProperties.Decision cfg) {
        Map<String, Set<Integer>> pagesWithKey = new HashMap<>();
        for (Map.Entry<Integer, List<String>> entry : linesByPage.entrySet()) {
            List<String> lines = entry.getValue();
            for (int index : headerFooterIndices(lines)) {
                String key = normalizeLine(lines.get(index));
                if (key.isEmpty()) {
                    continue;
                }
                pagesWithKey.computeIfAbsent(key, k -> new HashSet<>()).add(entry.getKey());
            }
        }
        int total = linesByPage.size();
        int threshold = Math.max(Math.max(1, cfg.getBoilerplateMinPages()),
                (int) Math.ceil(total * cfg.getBoilerplateMinPageRatio()));
        Set<String> out = new HashSet<>();
        pagesWithKey.forEach((key, pageNos) -> {
            if (pageNos.size() >= threshold) {
                out.add(key);
            }
        });
        return out;
    }

    /**
     * 页眉页脚样板行数（**只用于观测**，绝不影响 quality）。
     *
     * <p>整页都是样板行时返回 0：这页只有页眉，交给 min-content/短页日志去暴露，
     * 报成「整页被剥」没有可对比的正文行，反而会误导运维。</p>
     */
    static int strippableLines(List<String> lines, Set<String> boilerplate) {
        if (boilerplate.isEmpty() || lines.isEmpty()) {
            return 0;
        }
        Set<Integer> zone = headerFooterIndices(lines);
        int removed = 0;
        int keptNonEmpty = 0;
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            String key = normalizeLine(line);
            if (zone.contains(i) && !key.isEmpty() && boilerplate.contains(key)) {
                removed++;
            } else if (!line.isBlank()) {
                keptNonEmpty++;
            }
        }
        return keptNonEmpty == 0 ? 0 : removed;
    }

    private static int countNonEmpty(List<String> lines) {
        int n = 0;
        for (String line : lines) {
            if (!line.isBlank()) {
                n++;
            }
        }
        return n;
    }

    private OcrPageClassifier() {
    }
}