package com.example.ragagent.manage.admin.ocr;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;

/**
 * 页级保真复核（批 3-C）：视觉模型会“改写原文”，必须带可解释的原因码，绝不静默入库。
 *
 * <p><b>两类检查</b>：
 * <ul>
 *   <li>A. 无标准答案硬检查（纯扫描件只能靠这些）：EMPTY / TRUNCATED / LOW_QUALITY /
 *       REPEATED / TABLE_MALFORMED；</li>
 *   <li>B. 有文本层才做的对照（混合 PDF）：NUMBER_MISSING / LEN_SUSPECT；无文本层返回
 *       {@link #NO_TEXT_LAYER} 跳过，<b>不算失败</b>。</li>
 * </ul></p>
 *
 * <p>纯函数 + 静态文本层抽取；不调模型、不写库。阈值全部来自
 * {@code app.ocr.vision.fidelity.*}。</p>
 */
public final class OcrFidelityChecker {

    public static final String OK = "OK";
    public static final String EMPTY = "EMPTY";
    public static final String TRUNCATED = "TRUNCATED";
    public static final String LOW_QUALITY = "LOW_QUALITY";
    public static final String REPEATED = "REPEATED";
    public static final String TABLE_MALFORMED = "TABLE_MALFORMED";
    public static final String NUMBER_MISSING = "NUMBER_MISSING";
    public static final String LEN_SUSPECT = "LEN_SUSPECT";
    public static final String NO_TEXT_LAYER = "NO_TEXT_LAYER";

    /** 占位符（模型看不清时按提示写的字符）。 */
    static final char PLACEHOLDER = '⌷';

    private static final Pattern DIGITS = Pattern.compile("\\d+");
    private static final Pattern TABLE_SEPARATOR = Pattern.compile("^\\s*\\|?[\\s:\\-|]+\\|?\\s*$");

    public record Result(String reasonCode, boolean reviewRequired, double lenRatio, int numMissing) {
        public boolean noTextLayer() {
            return NO_TEXT_LAYER.equals(reasonCode);
        }
    }

    /**
     * 页级复核。
     *
     * @param text      模型输出（markdown）
     * @param textLayer 该页 PDF 文本层；无/空 → B 类跳过
     * @param cfg       vision 配置（含 fidelity 阈值）
     */
    public static Result check(String text, String textLayer, OcrProperties.Vision cfg) {
        String body = text == null ? "" : text;
        String stripped = body.strip();
        OcrProperties.Fidelity f = cfg.getFidelity();

        if (stripped.length() < f.getEmptyMinChars()) {
            return new Result(EMPTY, true, 0.0, 0);
        }
        // 触顶保护：OpenAI finish_reason=length 未进入最小契约（只有 content），
        // 用字符上限做保守启发（中文≈1 token/字，留 2 倍余量）。
        if (body.length() >= Math.max(1, cfg.getMaxTokens()) * 2) {
            return new Result(TRUNCATED, true, 0.0, 0);
        }
        long placeholders = body.chars().filter(c -> c == PLACEHOLDER).count();
        if (body.length() > 0 && (double) placeholders / body.length() > f.getPlaceholderRatioMax()) {
            return new Result(LOW_QUALITY, true, 0.0, 0);
        }
        if (hasRepeatedLine(body, f.getRepeatMin())) {
            return new Result(REPEATED, true, 0.0, 0);
        }
        if (body.indexOf('|') >= 0 && !tableWellFormed(body)) {
            return new Result(TABLE_MALFORMED, true, 0.0, 0);
        }

        String layer = textLayer == null ? "" : textLayer.strip();
        if (layer.isEmpty()) {
            return new Result(NO_TEXT_LAYER, false, 0.0, 0);
        }

        int total = 0;
        int matched = 0;
        Map<String, Integer> expected = digitCounts(layer);
        Map<String, Integer> actual = digitCounts(body);
        for (Map.Entry<String, Integer> e : expected.entrySet()) {
            total += e.getValue();
            matched += Math.min(e.getValue(), actual.getOrDefault(e.getKey(), 0));
        }
        int missing = total - matched;
        double recall = total == 0 ? 1.0 : (double) matched / total;
        if (total > 0 && recall < f.getDigitsRecallMin()) {
            return new Result(NUMBER_MISSING, true, ratio(body, layer), missing);
        }
        double ratio = ratio(body, layer);
        if (ratio < f.getLenRatioMin() || ratio > f.getLenRatioMax()) {
            return new Result(LEN_SUSPECT, true, ratio, missing);
        }
        return new Result(OK, false, ratio, missing);
    }

    /** 从 PDF 文本层抽指定页；图片/非 PDF/无文本层 → null（B 类跳过）。 */
    public static String textLayerOf(String ext, byte[] bytes, int pageNo) {
        if (ext == null || !"pdf".equalsIgnoreCase(ext) || bytes == null) {
            return null;
        }
        try (PDDocument pdf = Loader.loadPDF(bytes)) {
            if (pageNo < 1 || pageNo > pdf.getNumberOfPages()) {
                return null;
            }
            PDFTextStripper stripper = new PDFTextStripper();
            stripper.setStartPage(pageNo);
            stripper.setEndPage(pageNo);
            String text = stripper.getText(pdf);
            return text == null || text.isBlank() ? null : text;
        } catch (Exception e) {
            return null;
        }
    }

    private static double ratio(String body, String layer) {
        // 长度比只比“内容字符”：忽略空白与 Markdown 表格分隔符（|），否则视觉输出的
        // 表格排版（每列都带 ` | `）会把长度比推到 1.5+，与数字误报叠加成狼来了。
        int out = contentLength(body);
        int src = contentLength(layer);
        return src == 0 ? 0.0 : (double) out / src;
    }

    private static int contentLength(String text) {
        if (text == null) {
            return 0;
        }
        int n = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (!Character.isWhitespace(c) && c != '|') {
                n++;
            }
        }
        return n;
    }

    private static Map<String, Integer> digitCounts(String text) {
        Map<String, Integer> counts = new HashMap<>();
        Matcher m = DIGITS.matcher(normalizeDigits(text));
        while (m.find()) {
            counts.merge(m.group(), 1, Integer::sum);
        }
        return counts;
    }

    /**
     * 数字归一（3-C P1 修正）：全角数字折半角；**先按空白切词**，再只删词内数字之间的
     * 千分位（` , ， ' _ `）。
     *
     * <p>绝不能删空白：文本层的表格列与列之间就是空格（`… VMM-420 2 268,000.00 …`），
     * 删空格会把 `420`/`2`/`268,000.00` 粘成不存在的数字，模型输出的 markdown 用
     * `|` 分列不会粘 ⇒ 两侧数字集合错位、表格页系统性误报 NUMBER_MISSING。
     * 阈值不动。</p>
     */
    static String normalizeDigits(String text) {
        if (text == null || text.isBlank()) {
            return "";
        }
        StringBuilder out = new StringBuilder(text.length());
        for (String token : text.strip().split("[\\s\\u3000]+")) {
            if (token.isEmpty()) {
                continue;
            }
            StringBuilder folded = new StringBuilder(token.length());
            for (int i = 0; i < token.length(); i++) {
                char c = token.charAt(i);
                if (c >= '０' && c <= '９') {
                    folded.append((char) ('0' + (c - '０')));
                } else if (c == '，') {
                    folded.append(',');
                } else {
                    folded.append(c);
                }
            }
            String normalized = folded.toString().replaceAll("(?<=\\d)[,，'_](?=\\d)", "");
            if (out.length() > 0) {
                out.append(' ');
            }
            out.append(normalized);
        }
        return out.toString();
    }

    private static boolean hasRepeatedLine(String body, int repeatMin) {
        Map<String, Integer> counts = new HashMap<>();
        for (String line : body.split("\\R")) {
            String key = line.strip();
            if (key.isEmpty()) {
                continue;
            }
            int n = counts.merge(key, 1, Integer::sum);
            if (n >= Math.max(2, repeatMin)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 含 `|` 的 Markdown 表格校验：必须有分隔行，且表头/数据行 `|` 数一致。
     * 非表格文本（不含 `|`）由调用方先排除。
     */
    static boolean tableWellFormed(String body) {
        List<String> lines = new ArrayList<>();
        for (String line : body.split("\\R")) {
            if (line.indexOf('|') >= 0) {
                lines.add(line);
            }
        }
        if (lines.isEmpty()) {
            return true;
        }
        int separatorIndex = -1;
        for (int i = 0; i < lines.size(); i++) {
            String s = lines.get(i).strip();
            if (s.contains("-") && TABLE_SEPARATOR.matcher(s).matches()) {
                separatorIndex = i;
                break;
            }
        }
        if (separatorIndex < 0) {
            // 只有单行/片段表格（无表头分隔行）时不判 malformed：视觉模型对窄表可能
            // 只输出数据行，此处硬判会把真实表格误报（3-C P1 回归素材即此形态）。
            return true;
        }
        if (separatorIndex < 1) {
            return false;
        }
        int expected = pipeCount(lines.get(separatorIndex));
        for (String line : lines) {
            if (pipeCount(line) != expected) {
                return false;
            }
        }
        return true;
    }

    private static int pipeCount(String line) {
        int n = 0;
        for (int i = 0; i < line.length(); i++) {
            if (line.charAt(i) == '|') {
                n++;
            }
        }
        return n;
    }

    private OcrFidelityChecker() {
    }
}