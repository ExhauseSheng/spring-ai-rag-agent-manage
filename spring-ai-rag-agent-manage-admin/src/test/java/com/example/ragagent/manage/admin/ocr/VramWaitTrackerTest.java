package com.example.ragagent.manage.admin.ocr;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/**
 * P1-2：真显存不足必须能累计到 5min（5s 重投刷新 updated_at 不能吃掉兜底）。
 */
class VramWaitTrackerTest {

    @Test
    void accumulatesAcrossRetriesUntilTimeout() {
        VramWaitTracker tracker = new VramWaitTracker();
        long t0 = 1_000L;

        assertThat(tracker.noteShort(7L, t0)).isZero();
        assertThat(tracker.noteShort(7L, t0 + 100_000L)).isEqualTo(100_000L);
        assertThat(tracker.noteShort(7L, t0 + 300_000L)).isEqualTo(300_000L);

        tracker.clear(7L);
        assertThat(tracker.noteShort(7L, t0 + 400_000L)).isZero();
    }

    @Test
    void docIdsAreIndependent() {
        VramWaitTracker tracker = new VramWaitTracker();
        tracker.noteShort(1L, 0L);
        assertThat(tracker.noteShort(2L, 100L)).isZero();
        assertThat(tracker.noteShort(1L, 500L)).isEqualTo(500L);
    }
}
