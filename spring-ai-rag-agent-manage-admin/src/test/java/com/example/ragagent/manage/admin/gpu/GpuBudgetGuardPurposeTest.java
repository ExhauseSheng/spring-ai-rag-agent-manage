package com.example.ragagent.manage.admin.gpu;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import com.example.ragagent.manage.admin.ocr.OcrProperties;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

/**
 * P1.2-S39：purpose 维度锁测试。
 *
 * <p>装载后地板只属于 RERANK；OCR 永远装载前语义；OCR 准入只看宿主 + rerank 侧车占用诊断。
 * 旧 19 条 {@link GpuBudgetGuardTest} 一字不改，验证旧签名语义未变。</p>
 */
class GpuBudgetGuardPurposeTest {

    private static final int OCR_REQUIRED = 3214;

    private GpuProperties gpuProps;
    private OcrProperties ocrProps;
    private AtomicReference<GpuSnapshot> rerankSnapshot;
    private AtomicReference<GpuSnapshot> ocrSnapshot;
    private AtomicReference<GpuSnapshot> refreshedOcr;
    private EmbeddingEvictor evictor;

    @BeforeEach
    void setUp() {
        gpuProps = new GpuProperties();
        ocrProps = new OcrProperties();
        rerankSnapshot = new AtomicReference<>(rerankUp(false, 4858));
        ocrSnapshot = new AtomicReference<>(host(4858));
        refreshedOcr = new AtomicReference<>(host(4858));
        evictor = mock(EmbeddingEvictor.class);
    }

    private GpuBudgetGuard guard() {
        return new GpuBudgetGuard(gpuProps, source(rerankSnapshot, null),
                source(ocrSnapshot, refreshedOcr), evictor, ocrProps, new AtomicLong(0)::get);
    }

    private static GpuBudgetGuard guard(GpuProperties gpuProps, OcrProperties ocrProps,
                                         GpuSnapshot rerank, GpuSnapshot host) {
        AtomicReference<GpuSnapshot> r = new AtomicReference<>(rerank);
        AtomicReference<GpuSnapshot> h = new AtomicReference<>(host);
        return new GpuBudgetGuard(gpuProps, source(r, null), source(h, h), mock(EmbeddingEvictor.class),
                ocrProps, new AtomicLong(0)::get);
    }

    private static GpuProbeSource source(AtomicReference<GpuSnapshot> value,
                                         AtomicReference<GpuSnapshot> refreshTo) {
        return new GpuProbeSource() {
            @Override
            public GpuSnapshot snapshot() {
                return value.get();
            }

            @Override
            public void refreshAsync() {
            }

            @Override
            public GpuSnapshot refreshNow() {
                GpuSnapshot next = refreshTo == null ? value.get() : refreshTo.get();
                value.set(next);
                return next;
            }
        };
    }

    /** rerank 侧车“启动中/已装载”都算占用：model_loaded=false 也必须拒。 */
    private static GpuSnapshot rerankUp(boolean loaded, Integer free) {
        return new GpuSnapshot(true, 1L, true, "cuda", "fp16", true, free, null, loaded, "ok");
    }

    /** OCR 宿主快照：只看 hostFreeMib；device 字段不参与 OCR 判定。 */
    private static GpuSnapshot host(Integer free) {
        return new GpuSnapshot(true, 1L, free != null, free == null ? "unknown" : "cuda",
                null, free != null, null, free, null, free == null ? "host_fail" : "host_ok");
    }

    @Test
    void ocrDeniedWhenRerankSidecarIsStartingEvenIfModelNotLoaded() {
        // A1：sidecarUp=true 即拒绝（启动中也会吃 3108），且原因必须可诊断
        GpuSnapshot rerank = rerankUp(false, 2329);
        AtomicReference<GpuSnapshot> r = new AtomicReference<>(rerank);
        AtomicReference<GpuSnapshot> h = new AtomicReference<>(host(4858));
        GpuBudgetGuard guard = new GpuBudgetGuard(gpuProps, source(r, null), source(h, h),
                evictor, ocrProps, new AtomicLong(0)::get);

        assertThat(guard.tryAcquire(GpuPurpose.OCR, "ocr", OCR_REQUIRED)).isFalse();
        assertThat(guard.denyReasonOcr(h.get(), r.get(), OCR_REQUIRED))
                .isEqualTo(GpuBudgetGuard.RERANK_SIDECAR_OCCUPIED);
    }

    @Test
    void sameSnapshotOcrDeniedButRerankAllowed() {
        // 锁死对：modelLoaded=true/free=2329 → OCR 拒（3514），RERANK 放行（800）
        GpuSnapshot rerank = rerankUp(true, 2329);
        GpuBudgetGuard guard = guard(gpuProps, ocrProps, rerank, host(2329));

        assertThat(guard.allows(GpuPurpose.OCR, OCR_REQUIRED)).isFalse();
        assertThat(guard.allows(GpuPurpose.RERANK, GpuBudgetGuard.RERANK_REQUIRED_MIB)).isTrue();
    }

    @Test
    void ocrAdmissionPassesWhenHostHasEnoughFreeEvenIfOcrSidecarNotRunning() {
        // OCR 侧车未起（rerank 快照 sidecarUp=false、OCR 宿主快照 hostFree=4858）→ 准入通过
        GpuBudgetGuard guard = guard(gpuProps, ocrProps, GpuSnapshot.unknown(), host(4858));

        assertThat(guard.tryAcquire(GpuPurpose.OCR, "ocr", OCR_REQUIRED)).isTrue();
    }

    @Test
    void ocrRejectedWhenHostFreeBelow3514() {
        GpuBudgetGuard guard = guard(gpuProps, ocrProps, GpuSnapshot.unknown(), host(3400));

        assertThat(guard.allows(GpuPurpose.OCR, OCR_REQUIRED)).isFalse();
    }

    @Test
    void ocrRejectedWhenHostProbeFailed() {
        GpuBudgetGuard guard = guard(gpuProps, ocrProps, GpuSnapshot.unknown(), host(null));

        assertThat(guard.denyReasonOcr(host(null), GpuSnapshot.unknown(), OCR_REQUIRED))
                .isEqualTo("host_gpu_unavailable");
    }

    @Test
    void neverProbedIsProbePendingNotHostUnavailable() {
        // P1-2：冷启动快照 unknown（probedAtMs=0）必须可区分，否则会被误判成“没卡”
        assertThat(guard(gpuProps, ocrProps, GpuSnapshot.unknown(), host(null))
                .denyReasonOcr(GpuSnapshot.unknown(), GpuSnapshot.unknown(), OCR_REQUIRED))
                .isEqualTo("probe_pending");
    }

    @Test
    void coldOcrAdmissionPrewarmsOnceThenPasses() {
        // 真实生产路径：OcrGpuProbe 没有调度器；准入发现从未探测 → 同步 refreshNow 一次再判
        AtomicReference<GpuSnapshot> hostRef = new AtomicReference<>(GpuSnapshot.unknown());
        java.util.concurrent.atomic.AtomicInteger refreshes = new java.util.concurrent.atomic.AtomicInteger();
        GpuProbeSource coldOcr = new GpuProbeSource() {
            @Override
            public GpuSnapshot snapshot() {
                return hostRef.get();
            }

            @Override
            public void refreshAsync() {
            }

            @Override
            public GpuSnapshot refreshNow() {
                refreshes.incrementAndGet();
                hostRef.set(host(4858));
                return hostRef.get();
            }
        };
        GpuBudgetGuard guard = new GpuBudgetGuard(gpuProps,
                source(new AtomicReference<>(GpuSnapshot.unknown()), null), coldOcr, evictor,
                ocrProps, new AtomicLong(0)::get);

        assertThat(guard.allows(GpuPurpose.OCR, OCR_REQUIRED)).isTrue();
        assertThat(refreshes.get()).isEqualTo(1);
    }

    @Test
    void refreshNowReturnsFreshHostFreeAndIsUsedForDecision() {
        // 驱逐后不能吃 30s 旧缓存：refreshNow 必须拿到新 free
        GpuSnapshot stale = host(1750);
        AtomicReference<GpuSnapshot> h = new AtomicReference<>(stale);
        AtomicReference<GpuSnapshot> fresh = new AtomicReference<>(host(4858));
        GpuBudgetGuard guard = new GpuBudgetGuard(gpuProps, source(new AtomicReference<>(GpuSnapshot.unknown()), null),
                source(h, fresh), evictor, ocrProps, new AtomicLong(0)::get);

        GpuSnapshot now = guard.refreshNow(GpuPurpose.OCR);

        assertThat(now.hostFreeMib()).isEqualTo(4858);
        assertThat(guard.allows(GpuPurpose.OCR, OCR_REQUIRED)).isTrue();
    }

    @Test
    void ocrEvictUsesOcrSwitchWhileRerankKeepsOldSwitch() {
        when(evictor.unloadEmbedding()).thenReturn(true);
        GpuBudgetGuard guard = guard();

        // OCR 默认 evict-embedding=true；RERANK 仍受 gpu 开关（默认 false）
        assertThat(guard.evictEmbedding(GpuPurpose.OCR)).isEqualTo(5000);
        assertThat(guard.evictEmbedding(GpuPurpose.RERANK)).isEqualTo(-1);
    }

    @Test
    void warnCarriesRerankModelLoadedForOcrOccupied() {
        GpuSnapshot rerank = rerankUp(false, 2329);
        AtomicReference<GpuSnapshot> r = new AtomicReference<>(rerank);
        AtomicReference<GpuSnapshot> h = new AtomicReference<>(host(4858));
        GpuBudgetGuard guard = new GpuBudgetGuard(gpuProps, source(r, null), source(h, h),
                evictor, ocrProps, new AtomicLong(0)::get);

        Logger logger = (Logger) LoggerFactory.getLogger(GpuBudgetGuard.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            guard.tryAcquire(GpuPurpose.OCR, "ocr", OCR_REQUIRED);
        } finally {
            logger.detachAppender(appender);
        }

        assertThat(appender.list).filteredOn(e -> e.getLevel() == Level.WARN)
                .singleElement()
                .satisfies(e -> assertThat(e.getFormattedMessage())
                        .contains("purpose=ocr")
                        .contains("reason=rerank_sidecar_occupied")
                        .contains("threshold=3514")
                        .contains("modelLoaded=false"));
    }
}