package com.example.ragagent.manage.admin.retrieval;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/**
 * P1.1-S10 单测：rerank 送检文本按句边界截断（默认 512 字），
 * 避免把答案 span 切出送检文本（160 字硬截断实测 D05 -0.227 vs +2.176）。
 */
class RerankTruncationTest {

    @Test
    void cutsAtSentenceBoundaryWithoutExceedingLimit() {
        // 4 个 100 字句子（每句以 。结束），共 400+ 字；上限 250 → 应止于第 2 句末
        String sentence = "甲".repeat(99) + "。";
        String text = sentence.repeat(5);

        String out = HttpRerankClient.truncateAtSentence(text, 250);

        assertThat(out.length()).isLessThanOrEqualTo(250);
        assertThat(out).endsWith("。");
        assertThat(out).isEqualTo(sentence.repeat(2));
    }

    @Test
    void keepsWholeTextWhenShorterThanLimit() {
        String text = "短句一。短句二。";
        assertThat(HttpRerankClient.truncateAtSentence(text, 512)).isEqualTo(text);
    }

    @Test
    void hardCutsWhenFirstSentenceExceedsLimit() {
        // 首句 600 字无句末标点 → 找不到边界，必须硬截断到上限
        String text = "乙".repeat(600) + "。";
        String out = HttpRerankClient.truncateAtSentence(text, 512);

        assertThat(out).hasSize(512);
        assertThat(out).doesNotContain("。");
    }

    @Test
    void treatsNewlineAndEnglishPunctuationAsBoundaries() {
        assertThat(HttpRerankClient.truncateAtSentence("abc\ndefghij", 5)).isEqualTo("abc\n");
        assertThat(HttpRerankClient.truncateAtSentence("hello. world", 7)).isEqualTo("hello.");
        assertThat(HttpRerankClient.truncateAtSentence("甲；乙丙丁", 2)).isEqualTo("甲；");
    }

    @Test
    void nullAndBlankAreSafe() {
        assertThat(HttpRerankClient.truncateAtSentence(null, 512)).isEmpty();
        assertThat(HttpRerankClient.truncateAtSentence("", 512)).isEmpty();
    }

    @Test
    void preservesAnswerSpanBeyondOld160Limit() {
        // 模拟 D05：答案 span 在 chunk 第 138 字符之后；512 字句边界截断后必须仍包含它
        String prefix = "无关内容".repeat(35); // 140 字
        String span = "born on March 12, 1838, in London, England";
        String text = prefix + span + "。补充说明。";
        String out = HttpRerankClient.truncateAtSentence(text, 512);
        assertThat(out).contains(span);
    }
}