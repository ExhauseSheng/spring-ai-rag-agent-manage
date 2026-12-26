package com.example.ragagent.manage.admin.ocr;

import static com.example.ragagent.manage.admin.ocr.OcrPageClassifier.PageQuality.CLEAR_TEXT;
import static com.example.ragagent.manage.admin.ocr.OcrPageClassifier.PageQuality.NOISY_TEXT;
import static com.example.ragagent.manage.admin.ocr.OcrPageClassifier.PageQuality.NO_TEXT;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

/**
 * A1 §9.1：页级分类器纯函数用例（合成页文本，零文件/零网络）。
 *
 * <p>§13 复审决议的两条硬约束在这里守：判定下限仍是「非空白字符 ≥ 50」（标点/公式多的页
 * 不许因新分类器变成 OCR 页），噪声信号必须同时认 U+FFFD、PUA 与非法控制字符。</p>
 */
class OcrPageClassifierTest {

    private static final String FILLER = "内容完整且足够长的具体段落文字描述";

    /** 29 字正文尾（配合首字凑 30 字），用于「重复页眉 + 短正文」的 P1 回归构造。 */
    private static final String BODY_TAIL =
            "乙丙丁戊己庚辛壬癸子丑寅卯辰巳午未申酉戌亥角亢氐房心尾箕斗";

    private static OcrProperties.Decision cfg() {
        return new OcrProperties().getDecision();
    }

    private static List<OcrPageClassifier.PageSummary> pages(String... texts) {
        List<OcrPageClassifier.PageSummary> out = new ArrayList<>(texts.length);
        for (int i = 0; i < texts.length; i++) {
            out.add(OcrPageClassifier.summarize(i + 1, texts[i], false));
        }
        return out;
    }

    private static Map<Integer, OcrPageClassifier.PageQuality> classify(
            List<OcrPageClassifier.PageSummary> pages) {
        return OcrPageClassifier.classify(pages, cfg());
    }

    @Test
    void summaryKeepsCountersAndAtMostSixZoneKeys() {
        // S1 §6.3：zoneKeys 是 List（保留重复行），且只有首/尾各 3 个非空行
        OcrPageClassifier.PageSummary summary = OcrPageClassifier.summarize(3,
                "页眉行\n正文甲乙丙丁戊己庚辛壬癸\n正文子丑寅卯辰巳午未申酉\n"
                        + "正文戌亥角亢氐房心尾箕\n正文斗牛女虚危室壁\n页脚行", false);

        assertThat(summary.pageNo()).isEqualTo(3);
        assertThat(summary.extractionFailed()).isFalse();
        assertThat(summary.zoneKeys()).hasSize(6);
        assertThat(summary.zoneKeys()).containsExactly("页眉行", "正文甲乙丙丁戊己庚辛壬癸",
                "正文子丑寅卯辰巳午未申酉", "正文戌亥角亢氐房心尾箕", "正文斗牛女虚危室壁", "页脚行");
        assertThat(summary.nonEmptyLines()).isEqualTo(6);
        assertThat(summary.nonBlankChars()).isEqualTo(summary.zoneKeys().stream()
                .mapToInt(String::length).sum());
        assertThat(summary.alnumChars()).isEqualTo(summary.nonBlankChars());
        assertThat(summary.garbledChars()).isZero();
    }

    @Test
    void textLayerPagesAreClearText() {
        Map<Integer, OcrPageClassifier.PageQuality> q = classify(pages(
                "公司内部资料\n甲页正文" + FILLER.repeat(4),
                "公司内部资料\n乙页正文" + FILLER.repeat(4),
                "公司内部资料\n丙页正文" + FILLER.repeat(4)));

        assertThat(q.values()).containsOnly(CLEAR_TEXT);
    }

    @Test
    void blankPagesAreNoText() {
        Map<Integer, OcrPageClassifier.PageQuality> q = classify(pages("", "", ""));
        assertThat(q.values()).containsOnly(NO_TEXT);
    }

    @Test
    void onlyBlankPagesNeedOcrInMixedDocument() {
        Map<Integer, OcrPageClassifier.PageQuality> q = classify(pages(
                "甲页正文" + FILLER.repeat(4), "", "丙页正文" + FILLER.repeat(4)));

        assertThat(q.get(2)).isEqualTo(NO_TEXT);
        assertThat(q.get(1)).isEqualTo(CLEAR_TEXT);
        assertThat(q.get(3)).isEqualTo(CLEAR_TEXT);
    }

    @Test
    void repeatedPageHeaderIsStrippedButDoesNotChangeDecision() {
        // 深审 P1 修法 1：判定只用原始页文本 → 24 字重复页眉 + 30 字正文 = 54 字仍 CLEAR_TEXT。
        // 剥离结果只进日志（strippedLines=1 证明页眉确实被识别出来，但不参与判定）。
        String header = "本文件为内部资料请勿外传严禁复制转载全文违者必究";
        String rest = "一二三四五六七八九十甲乙丙";
        List<OcrPageClassifier.PageSummary> pages = pages(
                header + "\n" + "甲" + rest + "内容完整且足够长的描述性正文段落",
                header + "\n" + "乙" + rest + "内容完整且足够长的描述性正文段落",
                header + "\n" + "丙" + rest + "内容完整且足够长的描述性正文段落",
                header + "\n" + "丁" + rest + "内容完整且足够长的描述性正文段落");

        Map<Integer, OcrPageClassifier.PageStat> stats = OcrPageClassifier.analyze(pages, cfg());

        assertThat(stats.values()).as("页眉剥离不得把够用的文字层页翻成 OCR")
                .extracting(OcrPageClassifier.PageStat::quality).containsOnly(CLEAR_TEXT);
        assertThat(stats.values()).extracting(OcrPageClassifier.PageStat::strippedLines)
                .as("页眉仍被识别出来，只用于观测").containsOnly(1);
        assertThat(stats.values()).extracting(OcrPageClassifier.PageStat::nonBlankChars)
                .as("阈值按整页 54 字算").containsOnly(54);
    }

    @Test
    void repeatedHeaderWithShortDistinctBodyStaysClearText() {
        // 深审 §1 P1 构造：每页 60 字重复页眉 + 30 字各自不同的正文 = 90 字。
        // 旧判定（整页 90）CLEAR；若用剥离后的 30 字判就会 3/3 翻 OCR —— 白花钱且可能改写数字。
        String header = "本文件为内部资料严禁外传".repeat(5);
        List<OcrPageClassifier.PageSummary> pages = pages(
                header + "\n" + "甲" + BODY_TAIL,
                header + "\n" + "乙" + BODY_TAIL,
                header + "\n" + "丙" + BODY_TAIL);

        Map<Integer, OcrPageClassifier.PageStat> stats = OcrPageClassifier.analyze(pages, cfg());

        assertThat(stats.values()).extracting(OcrPageClassifier.PageStat::quality)
                .as("P1 回归：不得新增 OCR 页").containsOnly(CLEAR_TEXT);
        assertThat(stats.values()).extracting(OcrPageClassifier.PageStat::nonBlankChars)
                .isNotEmpty().containsOnly(90);
        assertThat(stats.values()).extracting(OcrPageClassifier.PageStat::strippedLines)
                .containsOnly(1);
    }

    @Test
    void repeatedLineInPageBodyIsNotStripped() {
        // 7 个非空行：第 0 行页眉跨页重复（剥），第 3 行跨页重复正文标签在页眉页脚区之外（留）。
        // strippedLines 必须只有 1；若误删正文中间行会变 2。
        String label = "重复出现的正文标签行".repeat(5);
        List<OcrPageClassifier.PageSummary> pages = pages(
                "内部资料页眉\n甲一二三四五\n甲六七八九十\n" + label + "\n甲甲乙乙丙\n甲丙丁戊己\n甲庚辛壬癸",
                "内部资料页眉\n乙一二三四五\n乙六七八九十\n" + label + "\n乙甲乙乙丙\n乙丙丁戊己\n乙庚辛壬癸",
                "内部资料页眉\n丙一二三四五\n丙六七八九十\n" + label + "\n丙甲乙乙丙\n丙丙丁戊己\n丙庚辛壬癸",
                "内部资料页眉\n丁一二三四五\n丁六七八九十\n" + label + "\n丁甲乙乙丙\n丁丙丁戊己\n丁庚辛壬癸");

        Map<Integer, OcrPageClassifier.PageStat> stats = OcrPageClassifier.analyze(pages, cfg());

        assertThat(stats.values()).extracting(OcrPageClassifier.PageStat::quality)
                .containsOnly(CLEAR_TEXT);
        assertThat(stats.values()).extracting(OcrPageClassifier.PageStat::strippedLines)
                .as("只删页眉页脚区，正文中间重复行不删").containsOnly(1);
    }

    @Test
    void pageNumberOnlyPageIsNoText() {
        // 纯页码/纯页眉页：“第 3 页”有效字符只有 1，靠 §13 第 2 条的“字母+数字 < 20”强信号兜住
        assertThat(classify(pages("第 1 页", "第 2 页", "第 3 页", "第 4 页")).values())
                .containsOnly(NO_TEXT);
        assertThat(classify(pages("12")).get(1)).isEqualTo(NO_TEXT);
    }

    @Test
    void numericTablePageStaysClearText() {
        // 纯数字表格页：非空白 60、字母+数字 60 → 不能被强信号误送 OCR
        String numbers = String.join("\n",
                "12345", "67890", "23456", "78901", "34567", "89012",
                "45678", "90123", "56789", "01234", "10987", "65432");

        assertThat(classify(pages(numbers)).get(1)).isEqualTo(CLEAR_TEXT);
    }

    @Test
    void punctuationHeavyPageStaysClearText() {
        // §13 第 2 条反向防护：公式/符号多的现有文字页不许跌破新判定而白花钱
        String formula = "a1+b2+c3+d4+e5+f6+g7+h8+i9+j0+k1" + "+-*/=()[]{}<>".repeat(2);

        assertThat(classify(pages(formula)).get(1)).isEqualTo(CLEAR_TEXT);
    }

    @Test
    void replacementCharsMakePageNoisy() {
        String noisy = "A".repeat(40) + "\uFFFD".repeat(20);

        assertThat(classify(pages(noisy)).get(1)).isEqualTo(NOISY_TEXT);
    }

    @Test
    void privateUseAreaCharsMakePageNoisy() {
        // §13 第 3 条：CMap 坏掉的文字层高频产出 PUA 而不是 U+FFFD
        String pua = "B".repeat(40) + "\uE000".repeat(10);

        assertThat(classify(pages(pua)).get(1)).isEqualTo(NOISY_TEXT);
    }

    @Test
    void sixPercentPrivateUseAreaCharsStayClearText() {
        // 深审 P2-2：图标字体（Wingdings 项目符号/复选框）会给正文掺几个 PUA，默认阈值放到 10%
        String iconHeavy = "B".repeat(94) + "\uE000".repeat(6);

        OcrPageClassifier.PageSummary summary = OcrPageClassifier.summarize(1, iconHeavy, false);
        assertThat((double) summary.garbledChars() / summary.nonWhitespaceChars())
                .isBetween(0.055, 0.065);
        assertThat(classify(pages(iconHeavy)).get(1)).isEqualTo(CLEAR_TEXT);
    }

    @Test
    void supplementaryPlaneLettersCountAsAlnum() {
        // 深审 P2-1：U+20000（𠀀）是代理对，按 char 判会漏计 → 60 个补充平面汉字曾被判 NO_TEXT
        String cjkExtB = "𠀀".repeat(60);

        assertThat(OcrPageClassifier.alnumChars(cjkExtB)).isEqualTo(60);
        assertThat(classify(pages(cjkExtB)).get(1)).isEqualTo(CLEAR_TEXT);
    }

    @Test
    void rareReplacementCharStaysClearText() {
        String almostClean = "A".repeat(99) + "\uFFFD";

        assertThat(classify(pages(almostClean)).get(1)).isEqualTo(CLEAR_TEXT);
    }

    @Test
    void shortBodyOfEightyCharsStaysClearText() {
        String body = "甲乙丙丁戊己庚辛壬癸".repeat(8);

        assertThat(classify(pages(body)).get(1)).as("80 汉字 ≥ 50，阈值边界不误判")
                .isEqualTo(CLEAR_TEXT);
    }

    @Test
    void singlePageExtractionFailureDoesNotAffectOtherPages() {
        List<OcrPageClassifier.PageSummary> pages = List.of(
                OcrPageClassifier.summarize(1, "", true),
                OcrPageClassifier.summarize(2, "乙页正文" + FILLER.repeat(4), false));

        Map<Integer, OcrPageClassifier.PageQuality> q = classify(pages);

        assertThat(q.get(1)).as("该页抽取异常 → 只有它降级 NO_TEXT").isEqualTo(NO_TEXT);
        assertThat(q.get(2)).isEqualTo(CLEAR_TEXT);
    }

    @Test
    void identicalSingleLinePagesAreNotEmptiedByBoilerplateStrip() {
        // §13 第 2 条零成本回归：剥离不得把整页清空（否则全文字 fixture 会新增 OCR 页）
        String same = "A".repeat(60);

        assertThat(classify(pages(same, same, same)).values()).containsOnly(CLEAR_TEXT);
    }

    @Test
    void normalizeLineCollapsesWhitespaceAndDigits() {
        assertThat(OcrPageClassifier.normalizeLine("  第 3 页 ")).isEqualTo("第 # 页");
        assertThat(OcrPageClassifier.normalizeLine("\tPage   12 / 30 ")).isEqualTo("Page # / #");
    }
}