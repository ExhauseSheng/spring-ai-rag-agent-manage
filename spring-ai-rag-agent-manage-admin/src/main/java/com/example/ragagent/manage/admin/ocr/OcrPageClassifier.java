package com.example.ragagent.manage.admin.ocr;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;

/**
 * 页级文字层抽取 + 分类：决定哪些页可以「直取文字层」、哪些页必须送云 OCR。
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
 * <p><b>流式（S1）</b>：{@link #extractPdf(byte[], OcrProperties.Decision)} 抽一页就总结一页、
 * 只留 {@link PageSummary}（计数器 + ≤6 个样板行 key），正文随即丢弃 ⇒ 保留内存只与页数有关。
 * 全档累计预算（{@code max-total-chars} / {@code max-zone-key-chars}，≤0 = 不限制）超限抛
 * {@link BudgetExceededException}，由调用方回退文字层解析（不 OCR、不 400）。</p>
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

    /**
     * 单页摘要（**不含正文**，S1 内存护栏）。
     *
     * <p>三个计数口径<b>故意不统一</b>，统一就会让判定漂移（§6 第 2 条）：
     * <ul>
     *   <li>{@code nonBlankChars}：UTF-16 <b>code unit</b> 计，等价于旧的
     *       {@code replaceAll("\\s","").length()}（ASCII {@code \s}）。判定下限「非空白字符 ≥ 50」
     *       沿用的是这个口径；改成 codePoint 会让补充平面汉字页的阈值语义变宽。</li>
     *   <li>{@code garbledChars / nonWhitespaceChars}：<b>char 循环</b> +
     *       {@code Character.isWhitespace(char)}。旧实现就是按 char 数，改 codePoint 会改变
     *       乱码占比（代理对被拆成两个 code unit 参与分母）。</li>
     *   <li>{@code alnumChars}：<b>codePoint</b>。汉字与补充平面汉字都算字母，按 char 数会把
     *       代理对漏计（𠀀 这类页会被误判 NO_TEXT）。</li>
     * </ul></p>
     *
     * @param zoneKeys 首 3 + 尾 3 个非空行的归一化 key（≤6；<b>List 保留重复</b>：同页两条
     *                 相同文本行都在 zone 内时必须算 2 行）
     */
    public record PageSummary(int pageNo, boolean extractionFailed, int nonBlankChars,
                              int alnumChars, int garbledChars, int nonWhitespaceChars,
                              int nonEmptyLines, List<String> zoneKeys) {
        public PageSummary {
            zoneKeys = zoneKeys == null ? List.of() : List.copyOf(zoneKeys);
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

    /** 全档文字层预算超限（S1 护栏）：{@code chars}=触发时累计值，{@code limit}=配置值。 */
    public static class BudgetExceededException extends RuntimeException {

        private final String kind;
        private final long chars;
        private final long limit;

        public BudgetExceededException(String kind, long chars, long limit) {
            super("PDF 文字层预算超限：" + kind + "=" + chars + "/" + limit);
            this.kind = kind;
            this.chars = chars;
            this.limit = limit;
        }

        public String kind() {
            return kind;
        }

        public long chars() {
            return chars;
        }

        public long limit() {
            return limit;
        }
    }

    /**
     * 逐页抽取 PDF 文字层并流式总结：抽一页 → 统计 → 只留摘要 → 丢弃正文。
     *
     * <p>整档 {@code Loader.loadPDF} 失败向上抛（调用方落 {@code pdf-parse-error}，不送云 OCR）；
     * 单页抽取异常只标记该页。预算超限抛 {@link BudgetExceededException}。</p>
     */
    static List<PageSummary> extractPdf(byte[] bytes, OcrProperties.Decision cfg) throws Exception {
        long maxTotalChars = cfg.getMaxTotalChars();
        long maxZoneKeyChars = cfg.getMaxZoneKeyChars();
        try (PDDocument pdf = Loader.loadPDF(bytes)) {
            int total = pdf.getNumberOfPages();
            List<PageSummary> out = new ArrayList<>(total);
            long totalChars = 0;
            long zoneKeyChars = 0;
            for (int p = 1; p <= total; p++) {
                String text;
                try {
                    PDFTextStripper stripper = new PDFTextStripper();
                    stripper.setStartPage(p);
                    stripper.setEndPage(p);
                    text = stripper.getText(pdf);
                } catch (Exception e) {
                    // 单页抽不出 ≠ 整档读不了：这一页本来就没文字可用 → 交给 OCR
                    out.add(summarize(p, "", true));
                    continue;
                }
                PageSummary summary = summarize(p, text, false);
                out.add(summary);
                // 到这里 text 已无引用（只被 summarize 用过）→ 可回收，正文不进 summaries
                totalChars += text.length();
                for (String key : summary.zoneKeys()) {
                    zoneKeyChars += key.length();
                }
                if (maxTotalChars > 0 && totalChars > maxTotalChars) {
                    throw new BudgetExceededException("totalChars", totalChars, maxTotalChars);
                }
                if (maxZoneKeyChars > 0 && zoneKeyChars > maxZoneKeyChars) {
                    throw new BudgetExceededException("zoneKeyChars", zoneKeyChars, maxZoneKeyChars);
                }
            }
            return out;
        }
    }

    /**
     * 单页总结：三个计数口径按 {@link PageSummary} 的约定分别统计（<b>不要合并</b>成一个循环，
     * 也不要把口径统一 —— 那会让判定漂移）。
     *
     * @param extractionFailed true=该页抽取抛异常，只影响这一页
     */
    static PageSummary summarize(int pageNo, String text, boolean extractionFailed) {
        if (extractionFailed) {
            return new PageSummary(pageNo, true, 0, 0, 0, 0, 0, List.of());
        }
        String body = text == null ? "" : text;
        int nonBlank = 0;
        for (int i = 0; i < body.length(); i++) {
            if (!isAsciiWhitespace(body.charAt(i))) {
                nonBlank++;
            }
        }
        int nonWhitespace = 0;
        int garbled = 0;
        for (int i = 0; i < body.length(); i++) {
            char c = body.charAt(i);
            if (Character.isWhitespace(c)) {
                continue;
            }
            nonWhitespace++;
            if (isGarbled(c)) {
                garbled++;
            }
        }
        int nonEmptyLines = 0;
        List<KeyedLine> first = new ArrayList<>(HEADER_FOOTER_LINES);
        Deque<KeyedLine> last = new ArrayDeque<>(HEADER_FOOTER_LINES);
        for (String line : body.split("\\R", -1)) {
            if (line.isBlank()) {
                continue;
            }
            String key = normalizeLine(line);
            if (nonEmptyLines < HEADER_FOOTER_LINES) {
                first.add(new KeyedLine(nonEmptyLines, key));
            }
            if (!key.isEmpty()) {
                last.addLast(new KeyedLine(nonEmptyLines, key));
                if (last.size() > HEADER_FOOTER_LINES) {
                    last.removeFirst();
                }
            }
            nonEmptyLines++;
        }
        List<String> zoneKeys = new ArrayList<>(HEADER_FOOTER_LINES * 2);
        for (KeyedLine keyed : first) {
            if (!keyed.key().isEmpty()) {
                zoneKeys.add(keyed.key());
            }
        }
        for (KeyedLine keyed : last) {
            if (keyed.index() >= HEADER_FOOTER_LINES && !keyed.key().isEmpty()) {
                zoneKeys.add(keyed.key());
            }
        }
        return new PageSummary(pageNo, false, nonBlank, alnumChars(body), garbled,
                nonWhitespace, nonEmptyLines, zoneKeys);
    }

    /** 页眉页脚区里的一行：{@code index}=非空行序号（用于首/尾区拼接）。 */
    private record KeyedLine(int index, String key) {
    }

    /** 页号 → 质量（按页序，未分类页不出现）。 */
    static Map<Integer, PageQuality> classify(List<PageSummary> pages, OcrProperties.Decision cfg) {
        Map<Integer, PageQuality> out = new LinkedHashMap<>();
        analyze(pages, cfg).forEach((pageNo, stat) -> out.put(pageNo, stat.quality()));
        return out;
    }

    /** 页号 → 判定明细（日志用；单一来源给 classify 复用，避免判定两遍口径漂移）。 */
    static Map<Integer, PageStat> analyze(List<PageSummary> pages, OcrProperties.Decision cfg) {
        Map<Integer, PageStat> out = new LinkedHashMap<>();
        if (pages == null || pages.isEmpty()) {
            return out;
        }
        Set<String> boilerplate = boilerplateKeys(pages, cfg);
        int minContent = Math.max(1, cfg.getMinContentChars());
        int minAlnum = Math.max(1, cfg.getMinAlnumChars());
        for (PageSummary page : pages) {
            if (page.extractionFailed()) {
                out.put(page.pageNo(),
                        new PageStat(page.pageNo(), PageQuality.NO_TEXT, 0, 0, 0.0, 0, 0));
                continue;
            }
            // 判定一律用**原始页文本**的计数（§13 第 2 条）：样板行识别只落 strippedLines。
            // 若拿剥离后的正文判，重复页眉 + 短正文页会从 CLEAR 翻成 OCR —— 白花钱、还可能把
            // 精确的数字文字层换成模型转录（深审 §1 P1）。
            double garbledRatio = page.nonWhitespaceChars() == 0
                    ? 0.0
                    : (double) page.garbledChars() / page.nonWhitespaceChars();
            PageQuality quality;
            if (page.nonBlankChars() == 0 || page.alnumChars() < minAlnum) {
                quality = PageQuality.NO_TEXT;
            } else if (page.nonBlankChars() < minContent) {
                quality = PageQuality.NO_TEXT;
            } else if (garbledRatio > cfg.getGarbledRatioMax()) {
                quality = PageQuality.NOISY_TEXT;
            } else {
                quality = PageQuality.CLEAR_TEXT;
            }
            out.put(page.pageNo(), new PageStat(page.pageNo(), quality, page.nonBlankChars(),
                    page.alnumChars(), garbledRatio, page.nonEmptyLines(),
                    strippableLines(page, boilerplate)));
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

    /** 不可信字符（char 口径）：U+FFFD + PUA（U+E000–U+F8FF）+ 非 {@code \n\t\r} 的控制字符。 */
    static boolean isGarbled(char c) {
        return c == '\uFFFD' || (c >= '\uE000' && c <= '\uF8FF') || isIllegalControl(c);
    }

    private static boolean isIllegalControl(char c) {
        return (c < 0x20 || (c >= 0x7F && c <= 0x9F)) && c != '\n' && c != '\t' && c != '\r';
    }

    /** Java 正则 {@code \s} 的 ASCII 集合：{@code [ \t\n\x0B\f\r]}（旧 contentChars 口径）。 */
    private static boolean isAsciiWhitespace(char c) {
        return c == ' ' || c == '\t' || c == '\n' || c == 0x0B || c == '\f' || c == '\r';
    }

    /** 出现在足够多页的页眉/页脚区里的归一化行 → 样板行（聚合时按 key→页号集合去重）。 */
    private static Set<String> boilerplateKeys(List<PageSummary> pages, OcrProperties.Decision cfg) {
        Map<String, Set<Integer>> pagesWithKey = new HashMap<>();
        for (PageSummary page : pages) {
            for (String key : page.zoneKeys()) {
                pagesWithKey.computeIfAbsent(key, k -> new HashSet<>()).add(page.pageNo());
            }
        }
        int total = pages.size();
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
    static int strippableLines(PageSummary page, Set<String> boilerplate) {
        if (boilerplate.isEmpty() || page.zoneKeys().isEmpty()) {
            return 0;
        }
        int removed = 0;
        for (String key : page.zoneKeys()) {
            if (boilerplate.contains(key)) {
                removed++;
            }
        }
        return page.nonEmptyLines() - removed == 0 ? 0 : removed;
    }

    private OcrPageClassifier() {
    }
}