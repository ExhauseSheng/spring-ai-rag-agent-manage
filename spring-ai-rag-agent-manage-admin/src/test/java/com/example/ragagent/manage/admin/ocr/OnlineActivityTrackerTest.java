package com.example.ragagent.manage.admin.ocr;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/**
 * 泄漏策略锁：inFlight &gt;30s 只 WARN，**不得返回 0**（否则长回答期间 OCR 会驱逐
 * embedding，导致 embedding 重载 + OCR 侧车同时占用而 OOM）。
 */
class OnlineActivityTrackerTest {

    @Test
    void staleInFlightStillBlocksIdle() {
        OnlineActivityTracker tracker = new OnlineActivityTracker();
        tracker.begin();
        long now = System.currentTimeMillis();

        assertThat(tracker.effectiveInFlight(now + 31_000L)).isEqualTo(1);
        assertThat(tracker.isIdle(now + 31_000L, 15_000L)).isFalse();

        tracker.end();
        assertThat(tracker.effectiveInFlight(now + 31_000L)).isZero();
        assertThat(tracker.isIdle(now + 31_000L, 15_000L)).isTrue();
    }

    @Test
    void endNeverGoesNegative() {
        OnlineActivityTracker tracker = new OnlineActivityTracker();
        tracker.begin();
        tracker.end();
        tracker.end();
        assertThat(tracker.inFlight()).isZero();
    }
}