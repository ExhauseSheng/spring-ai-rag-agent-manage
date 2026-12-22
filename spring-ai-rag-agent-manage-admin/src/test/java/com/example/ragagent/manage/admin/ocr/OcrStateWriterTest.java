package com.example.ragagent.manage.admin.ocr;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * P2-1：markPending 必须带 status='PARSING' 守卫，禁止 SUCCESS+PENDING 矛盾态。
 */
class OcrStateWriterTest {

    @Test
    void pendingRequiresParsingState() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.update(anyString(), any(), any(), any())).thenReturn(1);
        OcrStateWriter writer = new OcrStateWriter(jdbc);

        assertThat(writer.markPending(3L, 10, OcrEngineVersion.CURRENT)).isTrue();

        verify(jdbc).update(org.mockito.ArgumentMatchers.contains("status='PARSING'"),
                eq(10), eq(OcrEngineVersion.CURRENT), eq(3L));
    }

    @Test
    void pendingReturnsFalseWhenStateGuardBlocks() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.update(anyString(), any(), any(), any())).thenReturn(0);
        OcrStateWriter writer = new OcrStateWriter(jdbc);

        assertThat(writer.markPending(3L, 10, OcrEngineVersion.CURRENT)).isFalse();
    }
}