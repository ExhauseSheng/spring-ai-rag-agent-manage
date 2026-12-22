package com.example.ragagent.manage.admin.ocr;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * P2-1：markPending 必须带 status='PARSING' 守卫，禁止 SUCCESS+PENDING 矛盾态。
 */
class OcrStateWriterTest {

    @Test
    void pendingRequiresParsingState() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.update(anyString(), any(Object[].class))).thenReturn(1);
        OcrStateWriter writer = new OcrStateWriter(jdbc);

        assertThat(writer.markPending(3L, OcrEngineVersion.CURRENT)).isTrue();

        verify(jdbc).update(org.mockito.ArgumentMatchers.contains("status='PARSING'"),
                eq(OcrEngineVersion.CURRENT), eq(3L));
        verify(jdbc).update(org.mockito.ArgumentMatchers.contains("ocr_pages_total=NULL"),
                eq(OcrEngineVersion.CURRENT), eq(3L));
        verify(jdbc).update(org.mockito.ArgumentMatchers.contains("updated_at=NOW()"),
                eq(OcrEngineVersion.CURRENT), eq(3L));
    }

    @Test
    void waitingPendingAcceptsRunningAndClearsMarker() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.update(anyString(), any(Object[].class))).thenReturn(1);
        OcrStateWriter writer = new OcrStateWriter(jdbc);

        assertThat(writer.markWaitingPending(3L)).isTrue();
        verify(jdbc).update(org.mockito.ArgumentMatchers.contains("ocr_status IN ('PENDING','RUNNING')"),
                eq(3L));
        verify(jdbc).update(org.mockito.ArgumentMatchers.contains("ocr_fail_reason=NULL"),
                eq(3L));
    }

    @Test
    void startupTakeoverIncludesRunningAndRecentPendingSeparately() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForList(org.mockito.ArgumentMatchers.contains("ocr_status='RUNNING'"),
                eq(Long.class))).thenReturn(List.of(1L));
        when(jdbc.queryForList(org.mockito.ArgumentMatchers.contains("ocr_status='PENDING'"),
                eq(Long.class), any())).thenReturn(List.of(2L));
        when(jdbc.update(anyString())).thenReturn(1);
        OcrStateWriter writer = new OcrStateWriter(jdbc);

        OcrStateWriter.Takeover takeover = writer.takeoverOnStartup(300_000L);

        assertThat(takeover.running()).containsExactly(1L);
        assertThat(takeover.pending()).containsExactly(2L);
        assertThat(takeover.all()).containsExactly(1L, 2L);
        verify(jdbc).update(org.mockito.ArgumentMatchers.contains("ocr_status='RUNNING'"));
    }

    @Test
    void startupTakeoverDoesNotTakeOldPending() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForList(anyString(), eq(Long.class))).thenReturn(List.of());
        when(jdbc.queryForList(anyString(), eq(Long.class), any())).thenReturn(List.of());

        java.time.LocalDateTime before = java.time.LocalDateTime.now().minusSeconds(301);
        OcrStateWriter.Takeover takeover = new OcrStateWriter(jdbc).takeoverOnStartup(300_000L);

        assertThat(takeover.all()).isEmpty();
        org.mockito.ArgumentCaptor<java.time.LocalDateTime> captor =
                org.mockito.ArgumentCaptor.forClass(java.time.LocalDateTime.class);
        verify(jdbc).queryForList(org.mockito.ArgumentMatchers.contains("ocr_status='PENDING'"),
                eq(Long.class), captor.capture());
        // 边界=now-300s（绑定参数），早于该时刻的 PENDING 不进入接管集合
        assertThat(captor.getValue()).isAfter(before);
        verify(jdbc, org.mockito.Mockito.never()).update(anyString());
    }

    @Test
    void pendingReturnsFalseWhenStateGuardBlocks() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.update(anyString(), any(Object[].class))).thenReturn(0);
        OcrStateWriter writer = new OcrStateWriter(jdbc);

        assertThat(writer.markPending(3L, OcrEngineVersion.CURRENT)).isFalse();
    }
}