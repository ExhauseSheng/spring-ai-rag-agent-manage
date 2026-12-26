package com.example.ragagent.manage.admin.gpu;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 显存仲裁器（P1.2-S41；3-B 起只剩 RERANK 一个档位）。
 *
 * <p><b>两段式口径（实测，禁止“统一”）</b>：未装载 {@code max(required,min-free)}（3400）；
 * 已装载（侧车 {@code model_loaded=true}）只看 {@code post-load-min-free-vram-mib}（默认 800）。
 * 3-B 删除 OCR 档位时未改动这两个阈值与任何 rerank/embedding 判定。</p>
 *
 * <p>{@code app.gpu.enabled=false} 时 {@link #tryAcquire(String, int)} 恒放行——一键回滚。</p>
 */
@Component
public class GpuBudgetGuard {

    private static final Logger log = LoggerFactory.getLogger(GpuBudgetGuard.class);

    /** 单次 GPU rerank 实测占用（MiB，S41 实测）。仅用于「模型尚未装载」时的装载前准入。 */
    public static final int RERANK_REQUIRED_MIB = 3108;

    /** 库配置页展示：已开启但当前无可用显卡。 */
    public static final String RERANK_DISABLED_NO_GPU = "当前无可用显卡，精排不生效";

    static final long WARN_THROTTLE_MS = 60_000L;

    private final GpuProperties props;
    private final GpuProbeRouter router;
    private final EmbeddingEvictor evictor;
    private final LongSupplier clock;
    private final Map<String, Long> lastWarnAt = new ConcurrentHashMap<>();

    /** 三参构造保留给既有测试/字段默认。 */
    public GpuBudgetGuard(GpuProperties props, GpuProbeSource probe, EmbeddingEvictor evictor) {
        this(props, new GpuProbeRouter(probe), evictor, System::currentTimeMillis);
    }

    @Autowired
    public GpuBudgetGuard(GpuProperties props, GpuProbeRouter router, EmbeddingEvictor evictor) {
        this(props, router, evictor, System::currentTimeMillis);
    }

    GpuBudgetGuard(GpuProperties props, GpuProbeSource probe, EmbeddingEvictor evictor,
                   LongSupplier clock) {
        this(props, new GpuProbeRouter(probe), evictor, clock);
    }

    private GpuBudgetGuard(GpuProperties props, GpuProbeRouter router, EmbeddingEvictor evictor,
                           LongSupplier clock) {
        this.props = props;
        this.router = router;
        this.evictor = evictor;
        this.clock = clock;
    }

    /** 准入 + 结构化限流 WARN（拒绝时同一 reason 60s 一次）。 */
    public boolean tryAcquire(String purpose, int requiredMib) {
        if (!props.isEnabled()) {
            return true;
        }
        GpuSnapshot snapshot = router.snapshot();
        String reason = denyReason(snapshot, requiredMib);
        if (reason == null) {
            return true;
        }
        warnThrottled(purpose, reason, deviceOf(snapshot), freeOf(snapshot),
                threshold(snapshot, requiredMib), modelLoadedLabel(snapshot));
        return false;
    }

    /** 只读快照判定（不告警）。 */
    public boolean allows(int requiredMib) {
        if (!props.isEnabled()) {
            return true;
        }
        return denyReason(router.snapshot(), requiredMib) == null;
    }

    /** 请求路径补一条限流 WARN（不重新探测，只读快照）。 */
    public void warnDenied(String purpose, int requiredMib) {
        if (!props.isEnabled()) {
            return;
        }
        GpuSnapshot snapshot = router.snapshot();
        String reason = denyReason(snapshot, requiredMib);
        if (reason != null) {
            warnThrottled(purpose, reason, deviceOf(snapshot), freeOf(snapshot),
                    threshold(snapshot, requiredMib), modelLoadedLabel(snapshot));
        }
    }

    /** 触发一次后台探测刷新（受 probe-cache-ms 节流、去重）。 */
    public void requestRefresh() {
        if (props.isEnabled()) {
            router.refreshAsync();
        }
    }

    /** 驱逐 embedding（受 {@code app.gpu.evict-embedding-on-pressure}，默认 false）。 */
    public int evictEmbedding() {
        if (!props.isEvictEmbeddingOnPressure()) {
            return -1;
        }
        if (!evictor.unloadEmbedding()) {
            return -1;
        }
        router.refreshAsync();
        return props.getEmbeddingRewarmMs();
    }

    public boolean isGpuGateEnabled() {
        return props.isEnabled();
    }

    /** RERANK 两段判定。null = 放行。包内可见便于单测。 */
    String denyReason(GpuSnapshot snapshot, int requiredMib) {
        if (snapshot == null || snapshot.probedAtMs() == 0L) {
            return "probe_pending";
        }
        if (!snapshot.sidecarUp()) {
            return "sidecar_unreachable";
        }
        if (!snapshot.deviceIs(props.getRequireSidecarDevice())) {
            return "sidecar_device_" + (snapshot.device() == null ? "unknown" : snapshot.device());
        }
        Integer free = snapshot.freeMib();
        if (free == null) {
            return "free_mib_unknown";
        }
        if (free < threshold(snapshot, requiredMib)) {
            return snapshot.modelIsLoaded() ? "pressure_floor" : "insufficient_vram";
        }
        return null;
    }

    /** 装载前按用途阈值；装载后只按安全下限（独立配置，默认 800）。 */
    private int threshold(GpuSnapshot snapshot, int requiredMib) {
        if (snapshot.modelIsLoaded()) {
            return props.getPostLoadMinFreeVramMib();
        }
        return Math.max(requiredMib, props.getMinFreeVramMib());
    }

    private static String deviceOf(GpuSnapshot snapshot) {
        return snapshot == null || snapshot.device() == null ? "unknown" : snapshot.device();
    }

    private static Object freeOf(GpuSnapshot snapshot) {
        return snapshot == null || snapshot.freeMib() == null ? "unknown" : snapshot.freeMib();
    }

    private static String modelLoadedLabel(GpuSnapshot snapshot) {
        if (snapshot == null || snapshot.modelLoaded() == null) {
            return "unknown";
        }
        return snapshot.modelLoaded() ? "true" : "false";
    }

    private void warnThrottled(String purpose, String reason, String device, Object freeMib,
                               int threshold, String modelLoaded) {
        long now = clock.getAsLong();
        // 同一 purpose+reason 60s 内只打一条（避免请求路径刷屏）。
        String key = purpose + "|" + reason;
        Long previous = lastWarnAt.putIfAbsent(key, now);
        if (previous != null) {
            if (now - previous < WARN_THROTTLE_MS) {
                return;
            }
            lastWarnAt.put(key, now);
        }
        log.warn("GPU 仲裁拒绝 purpose={} reason={} device={} freeMib={} threshold={} modelLoaded={}",
                purpose, reason, device, freeMib, threshold, modelLoaded);
    }
}