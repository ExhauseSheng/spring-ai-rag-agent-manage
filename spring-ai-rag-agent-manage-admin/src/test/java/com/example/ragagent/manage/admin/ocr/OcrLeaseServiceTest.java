package com.example.ragagent.manage.admin.ocr;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.example.ragagent.manage.admin.gpu.GpuBudgetGuard;
import com.example.ragagent.manage.admin.gpu.GpuPurpose;

class OcrLeaseServiceTest {

    private OcrProperties props;
    private GpuBudgetGuard guard;
    private OcrSidecarLauncher launcher;
    private OnlineActivityTracker activity;
    private EmbeddingWarmer warmer;
    private OcrLeaseService lease;

    @BeforeEach
    void setUp() {
        props = new OcrProperties();
        props.setIdleMs(15_000L);
        props.setStarvationMs(600_000L);
        props.setRequiredMib(3214);
        props.setMarginMib(300);
        guard = mock(GpuBudgetGuard.class);
        launcher = mock(OcrSidecarLauncher.class);
        activity = mock(OnlineActivityTracker.class);
        warmer = mock(EmbeddingWarmer.class);
        lease = new OcrLeaseService(props, guard, launcher, activity, warmer);
        when(launcher.startAndWait()).thenReturn(OcrSidecarLauncher.LaunchResult.ok());
        when(guard.tryAcquire(eq(GpuPurpose.OCR), anyString(), eq(3214))).thenReturn(true);
    }

    @Test
    void idleAcquiresLeaseAndStartsSidecar() {
        when(activity.isIdle(anyLong(), eq(15_000L))).thenReturn(true);

        OcrLeaseService.LeaseOutcome outcome = lease.acquire();

        assertThat(outcome.granted()).isTrue();
        assertThat(lease.isExclusive()).isTrue();
        verify(launcher).startAndWait();
    }

    @Test
    void vramShortIsMarkedWhenEvictionStillCannotReachThreshold() {
        when(activity.isIdle(anyLong(), eq(15_000L))).thenReturn(true);
        when(guard.tryAcquire(eq(GpuPurpose.OCR), anyString(), eq(3214))).thenReturn(false);
        when(guard.evictEmbedding(GpuPurpose.OCR)).thenReturn(5000);
        when(guard.refreshNow(GpuPurpose.OCR)).thenReturn(new com.example.ragagent.manage.admin.gpu.GpuSnapshot(
                true, 1L, true, "cuda", null, true, null, 1000, false, "host_low"));
        props.setFreeRestoreTimeoutMs(100L);

        OcrLeaseService.LeaseOutcome outcome = lease.acquire();

        assertThat(outcome.granted()).isFalse();
        assertThat(outcome.busy()).isTrue();
        assertThat(outcome.vramShort()).isTrue();
        verify(launcher, never()).startAndWait();
    }

    @Test
    void busyYieldsWithoutTouchingGpu() {
        when(activity.isIdle(anyLong(), eq(15_000L))).thenReturn(false);
        when(activity.effectiveInFlight(anyLong())).thenReturn(1);

        OcrLeaseService.LeaseOutcome outcome = lease.acquire();

        assertThat(outcome.granted()).isFalse();
        assertThat(outcome.busy()).isTrue();
        verify(guard, never()).tryAcquire(any(), anyString(), anyInt());
        verify(launcher, never()).startAndWait();
    }

    @Test
    void releaseStopsSidecarConfirmsVramThenWarms() {
        when(activity.isIdle(anyLong(), eq(15_000L))).thenReturn(true);
        lease.acquire();
        when(launcher.stopAndAwaitFree()).thenReturn(true);
        when(warmer.warm()).thenReturn(true);

        assertThat(lease.release()).isTrue();

        verify(launcher).stopAndAwaitFree();
        verify(warmer).warm();
        assertThat(lease.isExclusive()).isFalse();
    }

    @Test
    void onlineRequestDuringLeaseTriggersPreempt() {
        when(activity.isIdle(anyLong(), eq(15_000L))).thenReturn(true);
        lease.acquire();
        when(activity.effectiveInFlight(anyLong())).thenReturn(1);

        assertThat(lease.shouldPreempt()).isTrue();
    }

    @Test
    void noPreemptWhenIdle() {
        when(activity.isIdle(anyLong(), eq(15_000L))).thenReturn(true);
        lease.acquire();
        when(activity.effectiveInFlight(anyLong())).thenReturn(0);
        when(activity.lastChatAt()).thenReturn(System.currentTimeMillis() - 60_000L);

        assertThat(lease.shouldPreempt()).isFalse();
    }
}