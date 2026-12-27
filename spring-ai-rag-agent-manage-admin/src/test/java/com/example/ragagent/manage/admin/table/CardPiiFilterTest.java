package com.example.ragagent.manage.admin.table;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** A6 PII 规则：caption 保留年级/班级、列样例白名单、号码一律 masked。 */
class CardPiiFilterTest {

    @Test
    void captionKeepsClassAndYearButMasksPersonName() {
        assertThat(CardPiiFilter.maskCaption("一年级三班花名册", 200))
                .isEqualTo("一年级三班花名册");
        assertThat(CardPiiFilter.maskCaption("2026级成绩单", 200)).isEqualTo("2026级成绩单");
        assertThat(CardPiiFilter.maskCaption("张三的成绩单", 200)).isEqualTo("<masked>的成绩单");
        assertThat(CardPiiFilter.maskCaption("客户王五的明细", 200)).contains("客户<masked>");
        assertThat(CardPiiFilter.maskCaption("学号 20260001 列表", 200)).contains("<masked>")
                .doesNotContain("20260001");
    }

    @Test
    void tooShortAfterMaskingReturnsNull() {
        assertThat(CardPiiFilter.maskCaption("张三", 200)).isNull();
        assertThat(CardPiiFilter.maskCaption(null, 200)).isNull();
    }

    @Test
    void sampleAllowListRequiresDimTimeAndSafeName() {
        assertThat(CardPiiFilter.sampleAllowed("班级", "班级", "TEXT", "DIM", false)).isTrue();
        assertThat(CardPiiFilter.sampleAllowed("月份", "月份", "DATE", "TIME", false)).isTrue();
        assertThat(CardPiiFilter.sampleAllowed("姓名", "姓名", "TEXT", "DIM", false)).isFalse();
        assertThat(CardPiiFilter.sampleAllowed("学号", "学号", "TEXT", "ID", false)).isFalse();
        assertThat(CardPiiFilter.sampleAllowed("金额", "金额", "MONEY", "MEASURE", false))
                .isFalse();
        assertThat(CardPiiFilter.sampleAllowed("班级", "班级", "TEXT", "DIM", true)).isFalse();
    }

    @Test
    void masksDigitsInSamplesButKeepsTimeValues() {
        assertThat(CardPiiFilter.maskSample("一年级三班", 24)).isEqualTo("一年级三班");
        assertThat(CardPiiFilter.maskSample("20260001", 24)).isEqualTo("<masked>");
        // P2-2：TIME 样例保留（月份/年月），学号仍掩
        assertThat(CardPiiFilter.maskSample("2026-01", 24)).isEqualTo("2026-01");
        assertThat(CardPiiFilter.maskSample("2026年1月", 24)).isEqualTo("2026年1月");
        assertThat(CardPiiFilter.maskSample("2026-01-05", 24)).isEqualTo("2026-01-05");
    }

    /** P2-2：带空格/中段/4 字的人名都要掩，年级班级保留。 */
    @Test
    void captionMasksNameVariants() {
        assertThat(CardPiiFilter.maskCaption("张三 的成绩单", 200)).isEqualTo("<masked>的成绩单");
        assertThat(CardPiiFilter.maskCaption("2026级张三成绩单", 200))
                .contains("<masked>").doesNotContain("张三");
        assertThat(CardPiiFilter.maskCaption("欧阳娜娜的成绩单", 200))
                .isEqualTo("<masked>的成绩单");
        assertThat(CardPiiFilter.maskCaption("张三先生的花名册", 200))
                .contains("<masked>").doesNotContain("张三");
        assertThat(CardPiiFilter.maskCaption("一年级三班成绩单", 200))
                .isEqualTo("一年级三班成绩单");
    }
}