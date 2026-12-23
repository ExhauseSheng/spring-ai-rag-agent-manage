package com.example.ragagent.manage.admin.usage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.example.ragagent.manage.admin.common.BizException;
import com.example.ragagent.manage.admin.usage.dto.UsageGroup;
import com.example.ragagent.manage.admin.usage.dto.UsageSummary;

/** A1 Service：日期/跨度/granularity 校验、day 补 0、user 未知用户 + 截断。 */
class UsageServiceTest {

    private static Map<String, Object> totals(long questions, long prompt, long completion,
                                              long cache, String cost, double avg, long interrupted) {
        Map<String, Object> row = new HashMap<>();
        row.put("qa_count", questions);
        row.put("prompt_tokens", prompt);
        row.put("completion_tokens", completion);
        row.put("cache_hit_tokens", cache);
        row.put("cost_usd", new BigDecimal(cost));
        row.put("avg_latency_ms", avg);
        row.put("interrupted_count", interrupted);
        return row;
    }

    private static Map<String, Object> group(String key, String label, long questions,
                                             long prompt, long completion, long cache,
                                             String cost, long latencySum, long interrupted) {
        Map<String, Object> row = new HashMap<>();
        row.put("grp_key", key);
        row.put("grp_label", label);
        row.put("qa_count", questions);
        row.put("prompt_tokens", prompt);
        row.put("completion_tokens", completion);
        row.put("cache_hit_tokens", cache);
        row.put("cost_usd", new BigDecimal(cost));
        row.put("latency_ms_sum", latencySum);
        row.put("interrupted_count", interrupted);
        return row;
    }

    @Test
    void rejectsFromAfterTo() {
        UsageReportMapper mapper = mock(UsageReportMapper.class);
        UsageService service = new UsageService(mapper);

        assertThatThrownBy(() -> service.summary("2026-12-10", "2026-12-01", null, null, "day"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("from 不能晚于 to");
        verify(mapper, never()).totals(any(), any(), any(), any());
    }

    @Test
    void rejectsSpanOverThreeHundredSixtyFiveDays() {
        UsageReportMapper mapper = mock(UsageReportMapper.class);
        UsageService service = new UsageService(mapper);

        // 2024-01-01 ~ 2025-01-01 = 367 天（含首尾）
        assertThatThrownBy(() -> service.summary("2024-01-01", "2025-01-01", null, null, "day"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("365");
    }

    @Test
    void rejectsInvalidGranularityAndIds() {
        UsageReportMapper mapper = mock(UsageReportMapper.class);
        UsageService service = new UsageService(mapper);

        assertThatThrownBy(() -> service.summary("2026-12-01", "2026-12-02", null, null, "week"))
                .isInstanceOf(BizException.class).hasMessageContaining("granularity");
        assertThatThrownBy(() -> service.summary("2026-12-01", "2026-12-02", "abc", null, "day"))
                .isInstanceOf(BizException.class).hasMessageContaining("kbId");
        assertThatThrownBy(() -> service.summary("2026-12-01", "2026-12-02", null, "-1", "day"))
                .isInstanceOf(BizException.class).hasMessageContaining("userId");
        assertThatThrownBy(() -> service.summary("2026/12/01", "2026-12-02", null, null, "day"))
                .isInstanceOf(BizException.class).hasMessageContaining("yyyy-MM-dd");
    }

    @Test
    void emptyDayRangeReturnsZerosAndFilledDays() {
        UsageReportMapper mapper = mock(UsageReportMapper.class);
        when(mapper.totals(any(), any(), any(), any()))
                .thenReturn(totals(0, 0, 0, 0, "0", 0.0, 0));
        when(mapper.byDay(any(), any(), any(), any())).thenReturn(List.of());
        UsageService service = new UsageService(mapper);

        UsageSummary summary = service.summary("2026-12-01", "2026-12-03", null, null, "day");

        assertThat(summary.questionCount()).isZero();
        assertThat(summary.costUsd()).isEqualByComparingTo(BigDecimal.ZERO);
        assertThat(summary.truncated()).isFalse();
        assertThat(summary.groupCount()).isEqualTo(3);
        assertThat(summary.groups()).hasSize(3);
        assertThat(summary.groups()).extracting(UsageGroup::key)
                .containsExactly("2026-12-01", "2026-12-02", "2026-12-03");
        assertThat(summary.groups()).allSatisfy(group -> {
            assertThat(group.questionCount()).isZero();
            assertThat(group.costUsd()).isEqualByComparingTo(BigDecimal.ZERO);
        });
    }

    @Test
    void dayGranularityZeroFillsMissingDaysAndUsesTotals() {
        UsageReportMapper mapper = mock(UsageReportMapper.class);
        when(mapper.totals(any(), any(), any(), any()))
                .thenReturn(totals(3, 30, 15, 6, "1.5", 123.0, 1));
        when(mapper.byDay(any(), any(), any(), any())).thenReturn(List.of(
                group("2026-12-02", "2026-12-02", 3, 30, 15, 6, "1.5", 369, 1)));
        UsageService service = new UsageService(mapper);

        UsageSummary summary = service.summary("2026-12-01", "2026-12-03", null, null, "day");

        assertThat(summary.questionCount()).isEqualTo(3);
        assertThat(summary.costUsd()).isEqualByComparingTo(new BigDecimal("1.5"));
        assertThat(summary.groups()).hasSize(3);
        assertThat(summary.groups().get(1).questionCount()).isEqualTo(3);
        assertThat(summary.groups().get(1).avgLatencyMs()).isEqualTo(123.0); // 369 / 3
        assertThat(summary.groups().get(0).questionCount()).isZero();
        assertThat(summary.groups().get(2).questionCount()).isZero();
        assertThat(summary.truncated()).isFalse();
    }

    @Test
    void userGranularityKeepsUnknownAsItsOwnKeyAndTruncatesAt200() {
        UsageReportMapper mapper = mock(UsageReportMapper.class);
        when(mapper.totals(any(), any(), any(), any()))
                .thenReturn(totals(200, 0, 0, 0, "0", 0.0, 0));
        List<Map<String, Object>> rows = new ArrayList<>();
        for (int i = 1; i <= 200; i++) {
            rows.add(group("u" + i, "用户" + i, 1, 0, 0, 0, String.valueOf(i), 100L, 0));
        }
        rows.add(group("unknown", "未知用户（无归属）", 1, 0, 0, 0, "1000", 100L, 1));
        when(mapper.byUser(any(), any(), any(), any())).thenReturn(rows);
        UsageService service = new UsageService(mapper);

        UsageSummary summary = service.summary("2026-12-01", "2026-12-02", null, null, "user");

        assertThat(summary.truncated()).isTrue();
        assertThat(summary.groupCount()).isEqualTo(201);
        assertThat(summary.groups()).hasSize(201);
        // 未知用户固定末位（倒数第二；最后一行是 __other__）
        assertThat(summary.groups().get(199).key()).isEqualTo("unknown");
        UsageGroup other = summary.groups().get(200);
        assertThat(other.key()).isEqualTo("__other__");
        assertThat(other.label()).isEqualTo("其他（1 个分组）");
        verify(mapper).byUser(any(), any(), any(), any());
        verify(mapper, never()).byKb(any(), any(), any(), any());
    }
}