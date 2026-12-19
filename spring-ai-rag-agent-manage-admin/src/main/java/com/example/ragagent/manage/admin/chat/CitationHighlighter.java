package com.example.ragagent.manage.admin.chat;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 引用原文高亮定位（P1.1 G8b）。
 *
 * <p><b>规则（可解释、可测试）</b>：答案按句末标点/换行分句；对第 n 条引用，
 * 优先使用答案中含 {@code [n]} 的句子（没有则用不含任何引用标记的句子，再没有才用全部）；
 * 每句先在原文中找“整句完全出现”，否则求句子与原文的最长公共子串，
 * 且长度需 ≥ {@code max(4, 句子长度/2)} 才计入。</p>
 *
 * <p><b>只返回偏移区间</b>，不产出 HTML——前端负责先转义再插入 {@code <mark>}，
 * 从根上避免把模型答案/文档原文当 HTML 执行。</p>
 */
public final class CitationHighlighter {

    /** 原文中的高亮区间（左闭右开）。 */
    public record TextRange(int start, int end) {
    }

    /** 引用标记 [n]，n 为 1~2 位数字。 */
    private static final Pattern MARKER = Pattern.compile("\\[(\\d{1,2})]");
    /** 句末标点与换行：分句边界。 */
    private static final Pattern SENTENCE_SEP = Pattern.compile("[。！？!?；;\\n\\r]+");
    /** 每个引用最多返回的高亮区间数（防超长答案产生过多 mark）。 */
    private static final int MAX_RANGES = 12;

    private CitationHighlighter() {
    }

    /**
     * @param answer  模型答案原文（含 [n] 标记）
     * @param content 引用分段原文
     * @param rank    引用编号 n（与 [n] 对应）
     * @return 排序并合并后的原文偏移区间；无命中返回空列表
     */
    public static List<TextRange> highlights(String answer, String content, int rank) {
        if (answer == null || answer.isBlank() || content == null || content.isEmpty()) {
            return List.of();
        }
        List<String> sentences = sentenceCandidates(answer, rank);
        List<TextRange> ranges = new ArrayList<>();
        for (String sentence : sentences) {
            if (sentence.length() < 4) {
                continue;
            }
            int exact = content.indexOf(sentence);
            if (exact >= 0) {
                ranges.add(new TextRange(exact, exact + sentence.length()));
                continue;
            }
            int minLcs = Math.max(4, (sentence.length() + 1) / 2);
            Match match = longestCommonSubstring(sentence, content);
            if (match != null && match.length() >= minLcs) {
                ranges.add(new TextRange(match.start, match.start + match.length()));
            }
        }
        return merge(content.length(), ranges);
    }

    /**
     * 选候选句：含 [n] 的句子优先；没有则取不含任何引用标记的句子；仍没有则取全部。
     *
     * <p>分句后若某片段只有引用标记（模型常写“结论。[1]”），把标记回挂到上一句，
     * 否则真正的答案句会被拆丢、导致高亮为空。</p>
     */
    static List<String> sentenceCandidates(String answer, int rank) {
        List<Segment> segments = new ArrayList<>();
        for (String part : SENTENCE_SEP.split(answer)) {
            String trimmed = part.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            java.util.Set<Integer> markers = markersOf(trimmed);
            String text = MARKER.matcher(trimmed).replaceAll("").trim();
            if (text.isEmpty() && !markers.isEmpty() && !segments.isEmpty()) {
                segments.get(segments.size() - 1).markers.addAll(markers);
                continue;
            }
            if (!text.isEmpty()) {
                segments.add(new Segment(text, markers));
            }
        }
        List<String> own = segments.stream().filter(s -> s.markers.contains(rank))
                .map(s -> s.text).toList();
        if (!own.isEmpty()) {
            return own;
        }
        List<String> neutral = segments.stream().filter(s -> s.markers.isEmpty())
                .map(s -> s.text).toList();
        return neutral.isEmpty() ? segments.stream().map(s -> s.text).toList() : neutral;
    }

    private static java.util.Set<Integer> markersOf(String value) {
        java.util.Set<Integer> out = new java.util.LinkedHashSet<>();
        var matcher = MARKER.matcher(value);
        while (matcher.find()) {
            try {
                out.add(Integer.parseInt(matcher.group(1)));
            } catch (NumberFormatException ignored) {
                // 超长编号（>2 位不会被正则匹配）或异常值忽略
            }
        }
        return out;
    }

    /** 分句中间态：去掉标记后的句子文本 + 该句携带的引用编号。 */
    private static final class Segment {
        private final String text;
        private final java.util.Set<Integer> markers;

        private Segment(String text, java.util.Set<Integer> markers) {
            this.text = text;
            this.markers = markers;
        }
    }

    /** 最长公共子串（返回首次出现的起点与长度；无公共字符返回 null）。 */
    static Match longestCommonSubstring(String a, String b) {
        int[] prev = new int[b.length() + 1];
        int bestLen = 0;
        int bestEndInB = -1;
        for (int i = 1; i <= a.length(); i++) {
            int[] cur = new int[b.length() + 1];
            for (int j = 1; j <= b.length(); j++) {
                if (a.charAt(i - 1) == b.charAt(j - 1)) {
                    cur[j] = prev[j - 1] + 1;
                    if (cur[j] > bestLen) {
                        bestLen = cur[j];
                        bestEndInB = j;
                    }
                }
            }
            prev = cur;
        }
        return bestLen == 0 ? null : new Match(bestEndInB - bestLen, bestLen);
    }

    /** 排序、裁剪越界、合并重叠/相邻区间。 */
    static List<TextRange> merge(int contentLength, List<TextRange> ranges) {
        List<TextRange> valid = ranges.stream()
                .filter(r -> r.start() >= 0 && r.end() <= contentLength && r.start() < r.end())
                .sorted(Comparator.comparingInt(TextRange::start))
                .toList();
        List<TextRange> out = new ArrayList<>();
        for (TextRange r : valid) {
            if (out.isEmpty()) {
                out.add(r);
                continue;
            }
            TextRange last = out.get(out.size() - 1);
            if (r.start() <= last.end()) {
                if (r.end() > last.end()) {
                    out.set(out.size() - 1, new TextRange(last.start(), r.end()));
                }
            } else {
                out.add(r);
            }
        }
        return out.size() > MAX_RANGES ? out.subList(0, MAX_RANGES) : out;
    }

    /** 最长公共子串结果（b 中的起点 + 长度）。 */
    record Match(int start, int length) {
    }
}