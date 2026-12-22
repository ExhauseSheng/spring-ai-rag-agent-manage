package com.example.ragagent.manage.admin.gpu;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

/**
 * P1.2-S41 显存仲裁器单测：放行/拒绝判定、GPU 关闭时的一键回滚语义、
 * 驱逐开关、同一原因 60s 只打一次结构化 WARN。
 */
class GpuBudgetGuardTest {

    private static final int RERANK_MIB = GpuBudgetGuard.RERANK_REQUIRED_MIB;

    private GpuProperties props;
    private AtomicReference<GpuSnapshot> snapshot;
    private AtomicBoolean refreshed;
    private GpuProbeSource source;
    private EmbeddingEvictor evictor;

    @BeforeEach
    void setUp() {
        props = new GpuProperties();
        snapshot = new AtomicReference<>(snapshot("cuda", 4858));
        refreshed = new AtomicBoolean(false);
        source = new GpuProbeSource() {
            @Override
            public GpuSnapshot snapshot() {
                return snapshot.get();
            }

            @Override
            public void refreshAsync() {
                refreshed.set(true);
            }
        };
        evictor = mock(EmbeddingEvictor.class);
    }

    private GpuBudgetGuard guard() {
        return new GpuBudgetGuard(props, source, evictor);
    }

    private GpuBudgetGuard guard(AtomicLong clock) {
        return new GpuBudgetGuard(props, source, evictor, clock::get);
    }

    private static GpuSnapshot snapshot(String device, Integer freeMib) {
        return new GpuSnapshot(true, 1L, true, device, "fp32", true, freeMib, 4000, false, "ok");
    }

    /** 侧车已把模型常驻（启动即 load）：free 是装载后的余量。 */
    private static GpuSnapshot loadedSnapshot(String device, Integer freeMib) {
        return new GpuSnapshot(true, 1L, true, device, "fp32", true, freeMib, 4000, true, "ok");
    }

    private static List<ILoggingEvent> captureWarns(Runnable action) {
        Logger logger = (Logger) LoggerFactory.getLogger(GpuBudgetGuard.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            action.run();
        } finally {
            logger.detachAppender(appender);
        }
        return appender.list;
    }

    @Test
    void denyReasonAllowsUnloadedWithEnoughVram() {
        assertThat(guard().denyReason(snapshot("cuda", 4858), RERANK_MIB)).isNull();
    }

    @Test
    void denyReasonRejectsUnloadedBelowPreloadThreshold() {
        // 装载前：max(3108, 3400)=3400
        assertThat(guard().denyReason(snapshot("cuda", 1750), RERANK_MIB)).isEqualTo("insufficient_vram");
    }

    @Test
    void denyReasonAllowsLoadedAbovePostLoadFloor() {
        // 装载后 free 2329 < 装载前 3400，但 >= post-load floor 800 → 放行
        assertThat(guard().denyReason(loadedSnapshot("cuda", 2329), RERANK_MIB)).isNull();
    }

    @Test
    void denyReasonRejectsLoadedBelowPostLoadFloor() {
        assertThat(guard().denyReason(loadedSnapshot("cuda", 700), RERANK_MIB)).isEqualTo("pressure_floor");
    }

    @Test
    void denyReasonTreatsUnknownModelLoadedAsUnloaded() {
        // 老侧车未报 model_loaded → 保守走装载前阈值（2329 < 3400）
        GpuSnapshot unknown = new GpuSnapshot(true, 1L, true, "cuda", "fp32", true, 2329, 4000, null, "ok");
        assertThat(guard().denyReason(unknown, RERANK_MIB)).isEqualTo("insufficient_vram");
    }

    @Test
    void allowsWhenCudaAndEnoughFreeVram() {
        assertThat(guard().tryAcquire("rerank", RERANK_MIB)).isTrue();
    }

    @Test
    void deniesWhenSidecarRunsOnCpuAndLogsStructuredWarn() {
        snapshot.set(snapshot("cpu", 4858));

        assertThat(guard().tryAcquire("rerank", RERANK_MIB)).isFalse();

        List<ILoggingEvent> warns = captureWarns(() -> guard().tryAcquire("rerank", RERANK_MIB));
        assertThat(warns).filteredOn(e -> e.getLevel() == Level.WARN).isNotEmpty();
        assertThat(warns.get(0).getFormattedMessage())
                .contains("reason=sidecar_device_cpu")
                .contains("device=cpu")
                // sidecar 报 4858、宿主报 4000 → 取更保守的 4000（WDDM 下 sidecar 会高估）
                .contains("freeMib=4000")
                .contains("threshold=3400");
    }

    @Test
    void deniesWhenFreeVramBelowThreshold() {
        // embedding 常驻后实测只剩 1750 MiB（4858 - 3108），远低于 3400 阈值
        snapshot.set(snapshot("cuda", 1750));

        assertThat(guard().tryAcquire("rerank", RERANK_MIB)).isFalse();

        List<ILoggingEvent> warns = captureWarns(() -> guard().tryAcquire("rerank", RERANK_MIB));
        assertThat(warns.get(0).getFormattedMessage())
                .contains("reason=insufficient_vram")
                .contains("freeMib=1750")
                .contains("threshold=3400")
                .contains("modelLoaded=false");
    }

    @Test
    void loadedModelUsesSafetyFloorNotPreloadThreshold() {
        // S41-P1：装载后实测 free=2329 < 装载前阈值 3400；若继续套用会「只能跑第一次」。
        snapshot.set(loadedSnapshot("cuda", 2329));

        assertThat(guard().tryAcquire("rerank", RERANK_MIB)).isTrue();
    }

    @Test
    void loadedModelBelowSafetyFloorIsRejectedAsPressureFloor() {
        snapshot.set(loadedSnapshot("cuda", 700));

        assertThat(guard().tryAcquire("rerank", RERANK_MIB)).isFalse();

        List<ILoggingEvent> warns = captureWarns(() -> guard().tryAcquire("rerank", RERANK_MIB));
        assertThat(warns.get(0).getFormattedMessage())
                .contains("reason=pressure_floor")
                .contains("freeMib=700")
                .contains("threshold=800")
                .contains("modelLoaded=true");
    }

    @Test
    void oldSidecarWithoutModelLoadedFlagIsTreatedAsNotLoaded() {
        // 老侧车没 model_loaded → 保守按未装载，套用 3400 阈值
        snapshot.set(new GpuSnapshot(true, 1L, true, "cuda", "fp32", true, 2329, 4000, null, "ok"));

        assertThat(guard().tryAcquire("rerank", RERANK_MIB)).isFalse();
    }

    @Test
    void deniesWhenFreeVramUnknown() {
        // 两侧都拿不到空闲显存（老侧车 + nvidia-smi 不可用）→ 未知即拒绝
        snapshot.set(new GpuSnapshot(true, 1L, true, "cuda", "fp32", true, null, null, false, "ok"));

        assertThat(guard().tryAcquire("rerank", RERANK_MIB)).isFalse();
    }

    @Test
    void deniesWhileProbeNeverSucceeded() {
        snapshot.set(GpuSnapshot.unknown());

        assertThat(guard().tryAcquire("rerank", RERANK_MIB)).isFalse();
    }

    @Test
    void gpuDisabledIsOneLineRollbackAndNeverWarns() {
        props.setEnabled(false);
        snapshot.set(snapshot("cpu", 0));

        List<ILoggingEvent> warns = captureWarns(() -> {
            assertThat(guard().tryAcquire("rerank", RERANK_MIB)).isTrue();
            assertThat(guard().allows(RERANK_MIB)).isTrue();
        });

        assertThat(warns).filteredOn(e -> e.getLevel() == Level.WARN).isEmpty();
    }

    @Test
    void sameReasonWarnsAtMostOncePerSixtySeconds() {
        snapshot.set(snapshot("cuda", 1750));
        AtomicLong clock = new AtomicLong(0L);
        GpuBudgetGuard guard = guard(clock);

        List<ILoggingEvent> warns = captureWarns(() -> {
            for (int i = 0; i < 5; i++) {
                long ignored = clock.getAndAdd(100L);
                assertThat(guard.tryAcquire("rerank", RERANK_MIB)).isFalse();
            }
            // 首次 WARN 落在 clock=100（getAndAdd 先自增再调用），过 60s 后应再打一次
            clock.set(60_101L);
            assertThat(guard.tryAcquire("rerank", RERANK_MIB)).isFalse();
        });

        assertThat(warns).filteredOn(e -> e.getLevel() == Level.WARN).hasSize(2);
    }

    @Test
    void evictEmbeddingIsRefusedUnlessExplicitlyEnabled() {
        assertThat(guard().evictEmbedding()).isEqualTo(-1);
        verify(evictor, never()).unloadEmbedding();
    }

    @Test
    void embeddingRewarmDefaultMatchesMeasuredValue() {
        // 实测重预热 3.51–3.99s；默认 5000（4s + 25% 余量），不许退回 10s 高估值
        assertThat(new GpuProperties().getEmbeddingRewarmMs()).isEqualTo(5_000);
    }

    @Test
    void evictEmbeddingReturnsConfiguredRewarmMsAndRefreshesSnapshot() {
        props.setEvictEmbeddingOnPressure(true);
        props.setEmbeddingRewarmMs(5_000);
        when(evictor.unloadEmbedding()).thenReturn(true);

        assertThat(guard().evictEmbedding()).isEqualTo(5_000);
        assertThat(refreshed.get()).isTrue();
    }

    @Test
    void evictEmbeddingReturnsMinusOneWhenOllamaCallFails() {
        props.setEvictEmbeddingOnPressure(true);
        when(evictor.unloadEmbedding()).thenReturn(false);

        assertThat(guard().evictEmbedding()).isEqualTo(-1);
    }
}