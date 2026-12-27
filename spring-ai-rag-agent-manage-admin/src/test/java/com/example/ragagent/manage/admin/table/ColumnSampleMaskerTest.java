package com.example.ragagent.manage.admin.table;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** A5 样例脱敏：邮箱/URL/电话/身份证/银行卡/超长数字 → masked；控制字符清洗；限长。 */
class ColumnSampleMaskerTest {

    @Test
    void masksPii() {
        assertThat(ColumnSampleMasker.mask("zhang.san@example.com", 64))
                .isEqualTo("<masked>");
        assertThat(ColumnSampleMasker.mask("https://example.com/a/b?x=1", 64))
                .isEqualTo("<masked>");
        assertThat(ColumnSampleMasker.mask("13800138000", 64)).isEqualTo("<masked>");
        assertThat(ColumnSampleMasker.mask("010-12345678", 64)).isEqualTo("<masked>");
        assertThat(ColumnSampleMasker.mask("110101199001011234", 64)).isEqualTo("<masked>");
        assertThat(ColumnSampleMasker.mask("6222021234567890123", 64)).isEqualTo("<masked>");
    }

    @Test
    void keepsOrdinaryTextAndStripsControlChars() {
        assertThat(ColumnSampleMasker.mask("甲公司\t销售", 64)).isEqualTo("甲公司 销售");
        assertThat(ColumnSampleMasker.mask("订单\u0007编号", 64)).isEqualTo("订单 编号");
    }

    @Test
    void truncatesToConfiguredLength() {
        assertThat(ColumnSampleMasker.mask("abcdefghij", 4)).isEqualTo("abcd");
        assertThat(ColumnSampleMasker.mask(null, 8)).isEmpty();
    }

    /** P1-4：学号/编号类 8 位数字、带分隔数字、全角数字都必须掩掉。 */
    @Test
    void masksShortIdsSeparatedDigitsAndFullWidth() {
        assertThat(ColumnSampleMasker.mask("20260001", 32)).isEqualTo("<masked>");
        assertThat(ColumnSampleMasker.mask("2026-0001", 32)).isEqualTo("<masked>");
        assertThat(ColumnSampleMasker.mask("2026 0001", 32)).isEqualTo("<masked>");
        String fullWidth = ColumnSampleMasker.mask("ＡＢＣ１２３４", 32);
        assertThat(fullWidth).contains("<masked>").doesNotContain("1234");
        assertThat(ColumnSampleMasker.mask("订单 20260001 号", 32))
                .contains("<masked>").doesNotContain("20260001");
    }

    /** P1-4：PII 表头的整列样例不外发。 */
    @Test
    void piiHeaderForcesWholeColumnMasking() {
        assertThat(ColumnSampleMasker.isPiiHeader("学号")).isTrue();
        assertThat(ColumnSampleMasker.isPiiHeader("客户名称")).isTrue();
        assertThat(ColumnSampleMasker.isPiiHeader("金额")).isFalse();
        assertThat(ColumnSampleMasker.mask("张三", 32, true)).isEqualTo("<masked>");
        assertThat(ColumnSampleMasker.mask("张三", 32, false)).isEqualTo("张三");
    }
}