package com.example.ragagent.manage.admin.ocr;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.Map;
import java.util.TreeMap;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 3-C：保真原因必须随 {@code replaceChunksAndComplete} 的同一条 UPDATE 写入
 * {@code document.ocr_fail_reason}，绝不“完成后单独补一次 UPDATE”。
 */
class OcrFidelityReasonTest {

    private static final String PAGE_FAILURE = "部分页识别失败：第 [3] 页";
    private static final String FIDELITY =
            "fidelity-review: p3:LOW_QUALITY; p5:NUMBER_MISSING";

    @Test
    void pageFailureAndFidelityAreCombinedWithFullWidthSemicolon() {
        assertThat(OcrTaskService.combineOcrFailReason(PAGE_FAILURE, FIDELITY))
                .isEqualTo(PAGE_FAILURE + "；" + FIDELITY);
    }

    @Test
    void successWithNeedsReviewCarriesPrefixAndNoPageFailure() {
        assertThat(OcrTaskService.combineOcrFailReason(null, FIDELITY)).isEqualTo(FIDELITY);
    }

    @Test
    void allOkStaysNullLikeBefore() {
        assertThat(OcrTaskService.combineOcrFailReason(null, "")).isNull();
        assertThat(OcrTaskService.combineOcrFailReason(null, null)).isNull();
    }

    @Test
    void truncationAt500KeepsFidelityPrefix() {
        String longPageFailure = "旧".repeat(500);

        String combined = OcrTaskService.combineOcrFailReason(longPageFailure, FIDELITY);

        assertThat(combined.length()).isLessThanOrEqualTo(500);
        assertThat(combined).as("截断只截页级失败文案，fidelity 前缀必须完整可辨识")
                .endsWith(FIDELITY);
    }

    @Test
    void summaryIsPageNumberAscending() {
        TreeMap<Integer, String> reasons = new TreeMap<>();
        reasons.put(5, OcrFidelityChecker.NUMBER_MISSING);
        reasons.put(3, OcrFidelityChecker.LOW_QUALITY);

        assertThat(OcrTaskService.fidelitySummary(reasons)).isEqualTo(FIDELITY);
        assertThat(OcrTaskService.fidelitySummary(Map.of())).isEmpty();
    }

    @Test
    void blockingWritesOneSingleUpdateCarryingOcrStatusAndReason() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.update(anyString(), org.mockito.ArgumentMatchers.<Object[]>any())).thenReturn(1);
        OcrStateWriter writer = new OcrStateWriter(jdbc);
        String combined = PAGE_FAILURE + "；" + FIDELITY;

        writer.markFidelityBlocked(9L, combined, "PARTIAL");

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Object[]> args = ArgumentCaptor.forClass(Object[].class);
        verify(jdbc).update(sql.capture(), args.capture());
        assertThat(sql.getValue())
                .contains("status='FAILED'")
                .contains("ocr_status=?")
                .contains("ocr_fail_reason=?")
                .doesNotContain("ocr_status='FAILED'");
        assertThat(args.getValue()).containsExactly("PARTIAL", combined, combined, 9L);
    }
}