package com.example.ragagent.manage.admin.chat;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.Test;

/** G8b 高亮规则单测：整句命中、最长公共子串、引用编号过滤、无命中、区间合并。 */
class CitationHighlighterTest {

    @Test
    void exactSentenceIsHighlightedInContent() {
        String answer = "第一步是安装 Java 21 [1]。";
        String content = "安装步骤：第一步是安装 Java 21。然后配置环境变量。";

        List<CitationHighlighter.TextRange> ranges = CitationHighlighter.highlights(answer, content, 1);

        assertThat(ranges).hasSize(1);
        assertThat(content.substring(ranges.get(0).start(), ranges.get(0).end()))
                .isEqualTo("第一步是安装 Java 21");
    }

    @Test
    void markerAfterSentencePunctuationStillHighlightsPreviousSentence() {
        // 真实模型常见写法：“结论。[1]”——标记单独成段，必须回挂到上一句
        String answer = "安装步骤第一步是安装 Java 21。 [1]";
        String content = "第一步：安装 Java 21。第二步：配置环境变量。";

        List<CitationHighlighter.TextRange> ranges = CitationHighlighter.highlights(answer, content, 1);

        assertThat(ranges).isNotEmpty();
        String marked = content.substring(ranges.get(0).start(), ranges.get(0).end());
        assertThat(marked).contains("安装 Java 21");
    }

    @Test
    void fallsBackToLongestCommonSubstring() {
        // 整句不完全出现（原文中间多了“之后”），退化为最长公共子串 “安装 Java 21 ”
        String answer = "安装 Java 21 并重启 [1]。";
        String content = "请先安装 Java 21 之后重启服务。";

        List<CitationHighlighter.TextRange> ranges = CitationHighlighter.highlights(answer, content, 1);

        assertThat(ranges).hasSize(1);
        String marked = content.substring(ranges.get(0).start(), ranges.get(0).end());
        assertThat(marked).contains("安装 Java 21");
        assertThat(marked).isNotBlank();
    }

    @Test
    void onlySentencesOfThisCitationRankAreUsed() {
        String answer = "苹果香蕉梨子都很好吃 [1]。火星探测器成功着陆 [2]。";
        String content = "新闻：火星探测器成功着陆，后续将开展探测。";

        // rank=1：候选句是第一条（原文没有）→ 不应拿第二条的句子去高亮
        assertThat(CitationHighlighter.highlights(answer, content, 1)).isEmpty();
        // rank=2：整句命中
        assertThat(CitationHighlighter.highlights(answer, content, 2)).hasSize(1);
    }

    @Test
    void noMatchProducesNoEmptyMarks() {
        List<CitationHighlighter.TextRange> ranges = CitationHighlighter.highlights(
                "完全无关的答案句子 [1]。", "另一段毫不相干的原文。", 1);

        assertThat(ranges).isEmpty();
        assertThat(CitationHighlighter.highlights(null, "x", 1)).isEmpty();
        assertThat(CitationHighlighter.highlights("答案 [1]", null, 1)).isEmpty();
        assertThat(CitationHighlighter.highlights("短 [1]。", "短", 1)).isEmpty();
    }

    @Test
    void mergeDropsOutOfBoundsAndOverlaps() {
        List<CitationHighlighter.TextRange> merged = CitationHighlighter.merge(20, List.of(
                new CitationHighlighter.TextRange(10, 14),
                new CitationHighlighter.TextRange(0, 5),
                new CitationHighlighter.TextRange(3, 8),
                new CitationHighlighter.TextRange(18, 25), // 越界 → 丢弃
                new CitationHighlighter.TextRange(5, 5)));  // 空区间 → 丢弃

        assertThat(merged).containsExactly(
                new CitationHighlighter.TextRange(0, 8),
                new CitationHighlighter.TextRange(10, 14));
    }

    @Test
    void rangesStayInsideOriginalContent() {
        String content = "第一步是安装 Java 21。第二步是配置。";
        List<CitationHighlighter.TextRange> ranges = CitationHighlighter.highlights(
                "第一步是安装 Java 21 [1]。", content, 1);
        assertThat(ranges).allSatisfy(r -> {
            assertThat(r.start()).isGreaterThanOrEqualTo(0);
            assertThat(r.end()).isLessThanOrEqualTo(content.length());
            assertThat(r.start()).isLessThan(r.end());
        });
    }
}