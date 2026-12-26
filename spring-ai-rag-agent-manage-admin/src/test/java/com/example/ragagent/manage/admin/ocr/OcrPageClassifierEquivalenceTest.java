package com.example.ragagent.manage.admin.ocr;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;

import org.junit.jupiter.api.Test;

import com.example.ragagent.manage.admin.ocr.OcrPageClassifier.PageQuality;
import com.example.ragagent.manage.admin.ocr.OcrPageClassifier.PageStat;

/**
 * S1 差分 oracle：把**旧全文算法**（A1 版逐行实现）原样复制进测试，与新流式摘要逐字段比对。
 *
 * <p>S1 只允许「少占内存」，不允许判定漂移。任何计数口径变化（nonBlank 用 codePoint、
 * garbled 用 codePoint、zone 用 Set 丢重复行…）都会让这里红。</p>
 */
class OcrPageClassifierEquivalenceTest {

    private static final OcrProperties.Decision CFG = new OcrProperties().getDecision();

    // ===== 旧全文算法副本（逐字照抄 A1 版实现，禁止在此“顺手优化”） =====

    private record OldStat(PageQuality quality, int nonBlankChars, int alnumChars,
                           double garbledRatio, int nonEmptyLines, int strippedLines) {
    }

    private static List<String> oldSplit(String text) {
        return List.of(text.split("\\R", -1));
    }

    private static String oldNormalize(String line) {
        return line == null ? "" : line.replaceAll("\\d+", "#").replaceAll("\\s+", " ").strip();
    }

    private static Set<Integer> oldZoneIndices(List<String> lines) {
        List<Integer> nonEmpty = new ArrayList<>();
        for (int i = 0; i < lines.size(); i++) {
            if (!lines.get(i).isBlank()) {
                nonEmpty.add(i);
            }
        }
        Set<Integer> out = new TreeSet<>();
        for (int i = 0; i < Math.min(3, nonEmpty.size()); i++) {
            out.add(nonEmpty.get(i));
        }
        for (int i = Math.max(0, nonEmpty.size() - 3); i < nonEmpty.size(); i++) {
            out.add(nonEmpty.get(i));
        }
        return out;
    }

    private static int oldNonBlank(String text) {
        return text.replaceAll("\\s", "").length();
    }

    private static int oldAlnum(String text) {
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

    private static double oldGarbledRatio(String text) {
        int total = 0;
        int bad = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (Character.isWhitespace(c)) {
                continue;
            }
            total++;
            if (c == '\uFFFD' || (c >= '\uE000' && c <= '\uF8FF')
                    || ((c < 0x20 || (c >= 0x7F && c <= 0x9F)) && c != '\n' && c != '\t' && c != '\r')) {
                bad++;
            }
        }
        return total == 0 ? 0.0 : (double) bad / total;
    }

    /** 旧版整档判定：先建样板行集合，再逐页逐行统计。 */
    private static Map<Integer, OldStat> oldAnalyze(List<String> texts, Set<Integer> failed) {
        Map<Integer, List<String>> linesByPage = new LinkedHashMap<>();
        for (int i = 0; i < texts.size(); i++) {
            int pageNo = i + 1;
            linesByPage.put(pageNo, failed.contains(pageNo) ? List.of() : oldSplit(texts.get(i)));
        }
        Map<String, Set<Integer>> pagesWithKey = new HashMap<>();
        for (Map.Entry<Integer, List<String>> entry : linesByPage.entrySet()) {
            List<String> lines = entry.getValue();
            for (int index : oldZoneIndices(lines)) {
                String key = oldNormalize(lines.get(index));
                if (!key.isEmpty()) {
                    pagesWithKey.computeIfAbsent(key, k -> new HashSet<>()).add(entry.getKey());
                }
            }
        }
        int total = linesByPage.size();
        int threshold = Math.max(Math.max(1, CFG.getBoilerplateMinPages()),
                (int) Math.ceil(total * CFG.getBoilerplateMinPageRatio()));
        Set<String> boilerplate = new HashSet<>();
        pagesWithKey.forEach((key, pageNos) -> {
            if (pageNos.size() >= threshold) {
                boilerplate.add(key);
            }
        });

        Map<Integer, OldStat> out = new LinkedHashMap<>();
        for (int i = 0; i < texts.size(); i++) {
            int pageNo = i + 1;
            String raw = texts.get(i);
            if (failed.contains(pageNo)) {
                out.put(pageNo, new OldStat(PageQuality.NO_TEXT, 0, 0, 0.0, 0, 0));
                continue;
            }
            List<String> lines = linesByPage.get(pageNo);
            int nonBlank = oldNonBlank(raw);
            int alnum = oldAlnum(raw);
            double garbled = oldGarbledRatio(raw);
            PageQuality quality;
            if (nonBlank == 0 || alnum < CFG.getMinAlnumChars()) {
                quality = PageQuality.NO_TEXT;
            } else if (nonBlank < CFG.getMinContentChars()) {
                quality = PageQuality.NO_TEXT;
            } else if (garbled > CFG.getGarbledRatioMax()) {
                quality = PageQuality.NOISY_TEXT;
            } else {
                quality = PageQuality.CLEAR_TEXT;
            }
            Set<Integer> zone = oldZoneIndices(lines);
            int removed = 0;
            int keptNonEmpty = 0;
            for (int index = 0; index < lines.size(); index++) {
                String line = lines.get(index);
                String key = oldNormalize(line);
                if (zone.contains(index) && !key.isEmpty() && boilerplate.contains(key)) {
                    removed++;
                } else if (!line.isBlank()) {
                    keptNonEmpty++;
                }
            }
            int stripped = keptNonEmpty == 0 ? 0 : removed;
            out.put(pageNo, new OldStat(quality, nonBlank, alnum, garbled,
                    (int) lines.stream().filter(l -> !l.isBlank()).count(), stripped));
        }
        return out;
    }

    // ===== 随机页生成 =====

    private record Corpus(List<String> texts, Set<Integer> failed) {
    }

    private static final String[] WORDS = {
        "合同", "金额", "日期", "甲方", "乙方", "条款", "编号", "备注", "签字", "盖章",
        "本文件为内部资料请勿外传", "第", "页", "共", "页", "合计"};
    private static final String[] JUNK = {"\uFFFD", "\uE000", "\uE001", "\u0007", "𠀀", "𠀁"};

    private static String randomLine(Random rnd, int maxLen) {
        int parts = 1 + rnd.nextInt(Math.max(1, maxLen / 4));
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts; i++) {
            int roll = rnd.nextInt(100);
            if (roll < 12) {
                sb.append(rnd.nextInt(1000));
            } else if (roll < 20) {
                sb.append(JUNK[rnd.nextInt(JUNK.length)]);
            } else if (roll < 30) {
                sb.append(' ');
            } else {
                sb.append(WORDS[rnd.nextInt(WORDS.length)]);
            }
        }
        return sb.toString();
    }

    private static Corpus randomCorpus(Random rnd) {
        int pages = 1 + rnd.nextInt(20);
        boolean sameHeader = rnd.nextBoolean();
        boolean numberedFooter = rnd.nextBoolean();
        String header = randomLine(rnd, 40);
        String footer = randomLine(rnd, 40);
        boolean sharedBodyLine = rnd.nextInt(4) == 0;
        String sharedBody = randomLine(rnd, 60);
        List<String> texts = new ArrayList<>(pages);
        Set<Integer> failed = new HashSet<>();
        for (int page = 1; page <= pages; page++) {
            if (rnd.nextInt(10) == 0) {
                failed.add(page);
                texts.add("");
                continue;
            }
            if (rnd.nextInt(8) == 0) {
                texts.add(rnd.nextBoolean() ? "" : "\n  \n\t\n");
                continue;
            }
            StringBuilder sb = new StringBuilder();
            if (sameHeader) {
                sb.append(header).append('\n');
            }
            int lines = rnd.nextInt(13);
            for (int i = 0; i < lines; i++) {
                if (sharedBodyLine && i == lines / 2) {
                    sb.append(sharedBody).append('\n');
                } else {
                    sb.append(randomLine(rnd, 1 + rnd.nextInt(80))).append('\n');
                }
            }
            if (numberedFooter) {
                sb.append("第 ").append(page).append(" 页 共 ").append(pages).append(" 页\n");
            } else if (rnd.nextBoolean()) {
                sb.append(footer).append('\n');
            }
            texts.add(sb.toString());
        }
        return new Corpus(texts, failed);
    }

    @Test
    void streamingSummaryMatchesFullTextAlgorithmOnEveryField() {
        Random rnd = new Random(20261226L);
        for (int group = 0; group < 200; group++) {
            Corpus corpus = randomCorpus(rnd);
            List<OcrPageClassifier.PageSummary> summaries = new ArrayList<>();
            for (int i = 0; i < corpus.texts().size(); i++) {
                int pageNo = i + 1;
                summaries.add(OcrPageClassifier.summarize(pageNo, corpus.texts().get(i),
                        corpus.failed().contains(pageNo)));
            }

            Map<Integer, PageStat> actual = OcrPageClassifier.analyze(summaries, CFG);
            Map<Integer, OldStat> expected = oldAnalyze(corpus.texts(), corpus.failed());

            assertThat(actual.keySet()).containsExactlyElementsOf(expected.keySet());
            for (Map.Entry<Integer, OldStat> entry : expected.entrySet()) {
                int pageNo = entry.getKey();
                OldStat want = entry.getValue();
                PageStat got = actual.get(pageNo);
                String label = "第 " + group + " 组 第 " + pageNo + " 页";
                assertThat(got.quality()).as(label + " quality").isEqualTo(want.quality());
                assertThat(got.nonBlankChars()).as(label + " nonBlank").isEqualTo(want.nonBlankChars());
                assertThat(got.alnumChars()).as(label + " alnum").isEqualTo(want.alnumChars());
                assertThat(got.garbledRatio()).as(label + " garbled")
                        .isCloseTo(want.garbledRatio(), within(1e-12));
                assertThat(got.nonEmptyLines()).as(label + " nonEmptyLines")
                        .isEqualTo(want.nonEmptyLines());
                assertThat(got.strippedLines()).as(label + " strippedLines")
                        .isEqualTo(want.strippedLines());
            }
        }
    }
}