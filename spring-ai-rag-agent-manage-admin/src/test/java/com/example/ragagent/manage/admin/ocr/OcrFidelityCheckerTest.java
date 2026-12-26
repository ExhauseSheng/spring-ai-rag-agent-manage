package com.example.ragagent.manage.admin.ocr;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/**
 * 3-C 保真闸门：能区分 OK / EMPTY / LOW_QUALITY / NUMBER_MISSING / TABLE_MALFORMED /
 * NO_TEXT_LAYER(跳过不算失败)；阈值来自配置。
 */
class OcrFidelityCheckerTest {

    private static OcrProperties.Vision cfg() {
        return new OcrProperties().getVision();
    }

    @Test
    void okWhenTextMatchesTextLayer() {
        String text = "第一页正文内容完整，金额 12345 元，日期 2026-12-26。";
        String layer = "第一页正文内容完整，金额 12345 元，日期 2026-12-26。";

        OcrFidelityChecker.Result r = OcrFidelityChecker.check(text, layer, cfg());

        assertThat(r.reasonCode()).isEqualTo(OcrFidelityChecker.OK);
        assertThat(r.reviewRequired()).isFalse();
        assertThat(r.numMissing()).isZero();
    }

    @Test
    void emptyWhenOutputTooShort() {
        OcrFidelityChecker.Result r = OcrFidelityChecker.check("太短", null, cfg());

        assertThat(r.reasonCode()).isEqualTo(OcrFidelityChecker.EMPTY);
        assertThat(r.reviewRequired()).isTrue();
    }

    @Test
    void lowQualityWhenPlaceholderRatioTooHigh() {
        String text = "⌷⌷⌷⌷⌷⌷⌷⌷⌷⌷正文内容完整但影印质量很差";

        OcrFidelityChecker.Result r = OcrFidelityChecker.check(text, null, cfg());

        assertThat(r.reasonCode()).isEqualTo(OcrFidelityChecker.LOW_QUALITY);
        assertThat(r.reviewRequired()).isTrue();
    }

    @Test
    void numberMissingWhenDigitsDisappearAgainstTextLayer() {
        String text = "金额 100 元，日期 2026-12-26。";
        String layer = "金额 123 元，日期 2026-12-26。";

        OcrFidelityChecker.Result r = OcrFidelityChecker.check(text, layer, cfg());

        assertThat(r.reasonCode()).isEqualTo(OcrFidelityChecker.NUMBER_MISSING);
        assertThat(r.reviewRequired()).isTrue();
        assertThat(r.numMissing()).isGreaterThan(0);
    }

    /**
     * A1 §9.3：{@code LEN_SUSPECT} 直测（此前删掉该分支也全绿）。
     * 无数字 → 跳过 NUMBER_MISSING，只剩长度比可判。
     */
    @Test
    void lenSuspectWhenOutputIsFarShorterThanTextLayer() {
        String layer = "甲乙丙丁戊己庚辛壬癸".repeat(10);
        String text = "甲乙丙丁戊己庚辛壬癸".repeat(5);

        OcrFidelityChecker.Result r = OcrFidelityChecker.check(text, layer, cfg());

        assertThat(r.reasonCode()).isEqualTo(OcrFidelityChecker.LEN_SUSPECT);
        assertThat(r.reviewRequired()).isTrue();
        assertThat(r.lenRatio()).isBetween(0.45, 0.55);
    }

    /** A1 §9.3 上界：输出明显长于文字层也要标出来。 */
    @Test
    void lenSuspectWhenOutputIsFarLongerThanTextLayer() {
        String layer = "甲乙丙丁戊己庚辛壬癸".repeat(10);
        String text = "甲乙丙丁戊己庚辛壬癸".repeat(16);

        OcrFidelityChecker.Result r = OcrFidelityChecker.check(text, layer, cfg());

        assertThat(r.reasonCode()).isEqualTo(OcrFidelityChecker.LEN_SUSPECT);
        assertThat(r.reviewRequired()).isTrue();
        assertThat(r.lenRatio()).isBetween(1.5, 1.7);
    }

    @Test
    void tableMalformedWhenPipeCountsInconsistent() {
        String text = "| A | B |\n| --- | --- |\n| 1 | 2 | 3 |\n";
        String layer = null;

        OcrFidelityChecker.Result r = OcrFidelityChecker.check(text, layer, cfg());

        assertThat(r.reasonCode()).isEqualTo(OcrFidelityChecker.TABLE_MALFORMED);
        assertThat(r.reviewRequired()).isTrue();
    }

    @Test
    void noTextLayerSkipsBClassChecksAndIsNotAFailure() {
        String text = "纯扫描件没有文本层可比，但转录内容长度正常且没有坏表格。";

        OcrFidelityChecker.Result r = OcrFidelityChecker.check(text, null, cfg());

        assertThat(r.reasonCode()).isEqualTo(OcrFidelityChecker.NO_TEXT_LAYER);
        assertThat(r.reviewRequired()).as("无文本层跳过，不算失败").isFalse();
    }

    @Test
    void wellFormedTablePasses() {
        String text = "| A | B |\n| --- | --- |\n| 1 | 2 |\n";
        String layer = null;

        OcrFidelityChecker.Result r = OcrFidelityChecker.check(text, layer, cfg());

        assertThat(r.reasonCode()).isEqualTo(OcrFidelityChecker.NO_TEXT_LAYER);
        assertThat(r.reviewRequired()).isFalse();
    }

    @Test
    void thousandsSeparatorAndFullWidthDigitsAreNormalizedBeforeCompare() {
        String text = "金额 1234567.89 元，日期 2026-12-26。";
        String layer = "金额 1,234,567.89 元，日期 2026-12-26。";

        OcrFidelityChecker.Result r = OcrFidelityChecker.check(text, layer, cfg());

        assertThat(r.reasonCode()).as("千分位差异不应误报 NUMBER_MISSING")
                .isEqualTo(OcrFidelityChecker.OK);
        assertThat(r.numMissing()).isZero();
    }

    @Test
    void missingDigitStillDetectedAfterNormalization() {
        String text = "金额 1234567.8 元，日期 2026-12-26。";
        String layer = "金额 1,234,567.89 元，日期 2026-12-26。";

        OcrFidelityChecker.Result r = OcrFidelityChecker.check(text, layer, cfg());

        assertThat(r.reasonCode()).as("归一后仍能发现真的少一位").isEqualTo(OcrFidelityChecker.NUMBER_MISSING);
        assertThat(r.numMissing()).isGreaterThan(0);
    }

    @Test
    void tableRowWithColumnSpacesIsNotMisreportedAsNumberMissing() {
        // 3-C P1 真实数据：文本层列间空格不许被当千分位删除（否则 420+2+268000 粘连）
        String layer = "1 高精度伺服电机 台 2 268,000.00 536,000.00";
        String text = "| 1 | 高精度伺服电机 | 台 | 2 | 268,000.00 | 536,000.00 |";

        OcrFidelityChecker.Result r = OcrFidelityChecker.check(text, layer, cfg());

        assertThat(r.reasonCode()).as("表格列间空格不应触发 NUMBER_MISSING")
                .isEqualTo(OcrFidelityChecker.OK);
        assertThat(r.numMissing()).isZero();
    }

    @Test
    void tableRowWithReallyMissingAmountStillReportsNumberMissing() {
        String layer = "1 高精度伺服电机 台 2 268,000.00 536,000.00";
        String text = "| 1 | 高精度伺服电机 | 台 | 2 | 268,000.00 |";

        OcrFidelityChecker.Result r = OcrFidelityChecker.check(text, layer, cfg());

        assertThat(r.reasonCode()).isEqualTo(OcrFidelityChecker.NUMBER_MISSING);
        assertThat(r.numMissing()).isGreaterThan(0);
    }
}