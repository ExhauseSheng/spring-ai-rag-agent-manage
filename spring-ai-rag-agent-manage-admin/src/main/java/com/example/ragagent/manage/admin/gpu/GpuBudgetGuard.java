package com.example.ragagent.manage.admin.gpu;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 显存仲裁器（P1.2-S41）：所有 GPU 用途（在线 rerank、S39/S40 GPU OCR）共用的准入/驱逐语义。
 *
 * <p><b>直算依据</b>：6144 MiB 卡空闲可用 4858 MiB；embedding 3108 + rerank 3108 = 6216，
 * embedding 常驻后只剩 1750 &lt; 3400 阈值 → 在线 rerank 与 embedding 不能共存。</p>
 *
 * <p><b>API</b>：
 * <ul>
 *   <li>{@link #tryAcquire(String, int)}：准入判定 + 结构化 WARN（同一原因 60s 一次）；</li>
 *   <li>{@link #allows(int)}：只读内存快照、不告警（请求路径 / isEnabled 用）；</li>
 *   <li>{@link #release()}：外部进程持有的显存不在 JVM 内释放，保留语义给将来的进程内模型；</li>
 *   <li>{@link #evictEmbedding()}：显式开关下驱逐 Ollama embedding，返回重新预热预算，失败 -1。</li>
 * </ul>
 *
 * <p>{@code app.gpu.enabled=false} 时 {@link #tryAcquire} 恒放行、不探测不告警——一键回滚。</p>
 */
@Component
public class GpuBudgetGuard {

    private static final Logger log = LoggerFactory.getLogger(GpuBudgetGuard.class);

    /** 单次 GPU rerank 实测占用（MiB，S41 实测）。仅用于「模型尚未装载」时的装载前准入。 */
    public static final int RERANK_REQUIRED_MIB = 3108;

    // 模型已常驻时的安全下限由 app.gpu.post-load-min-free-vram-mib 配置（默认 800）；
// 装载后 free 必然低于装载前阈值（实测装载后 free≈2329 < 3400），继续套用装载前阈值会把
// GPU rerank 永久拒绝，因此两段式只在地板值上判定。此处不再保留同义常量，避免“两个真值”。

    /** 库配置页展示：已开启但当前无可用显卡。 */
    public static final String RERANK_DISABLED_NO_GPU = "当前无可用显卡，精排不生效";

    static final long WARN_THROTTLE_MS = 60_000L;

    private final GpuProperties props;
    private final GpuProbeSource probe;
    private final EmbeddingEvictor evictor;
    private final LongSupplier clock;
    private final Map<String, Long> lastWarnAt = new ConcurrentHashMap<>();

    @Autowired
    public GpuBudgetGuard(GpuProperties props, GpuProbeSource probe, EmbeddingEvictor evictor) {
        this(props, probe, evictor, System::currentTimeMillis);
    }

    GpuBudgetGuard(GpuProperties props, GpuProbeSource probe, EmbeddingEvictor evictor,
                   LongSupplier clock) {
        this.props = props;
        this.probe = probe;
        this.evictor = evictor;
        this.clock = clock;
    }

    /**
     * 准入：显存/设备足够才放行。拒绝时打结构化 WARN
     * {@code reason= / device= / freeMib= / threshold=}，同一原因 60 s 内只打一次。
     */
    public boolean tryAcquire(String purpose, int requiredMib) {
        if (!props.isEnabled()) {
            return true;
        }
        GpuSnapshot snapshot = probe.snapshot();
        String reason = denyReason(snapshot, requiredMib);
        if (reason == null) {
            return true;
        }
        warnThrottled(purpose, reason, snapshot, requiredMib);
        return false;
    }

    /** 只读快照判定（不告警）；供请求路径与 RerankService.isEnabled() 使用。 */
    public boolean allows(int requiredMib) {
        return !props.isEnabled() || denyReason(probe.snapshot(), requiredMib) == null;
    }

    /** 请求路径发现被拒时补一条限流 WARN（不重复做探测）。 */
    public void warnDenied(String purpose, int requiredMib) {
        if (!props.isEnabled()) {
            return;
        }
        GpuSnapshot snapshot = probe.snapshot();
        String reason = denyReason(snapshot, requiredMib);
        if (reason != null) {
            warnThrottled(purpose, reason, snapshot, requiredMib);
        }
    }

    /** 触发一次后台探测刷新（受 probe-cache-ms 节流、去重；不阻塞调用方）。 */
    public void requestRefresh() {
        if (props.isEnabled()) {
            probe.refreshAsync();
        }
    }

    /** 释放：当前 GPU 用途都在外部进程（sidecar/Ollama/Paddle），JVM 内无占用需归还。 */
    public void release() {
        // no-op：保留 API，供 S39/S40 进程内模型或未来统一显存池复用。
    }

    /**
     * 驱逐 Ollama embedding；仅在显式开关打开时执行。
     *
     * @return 配置的重新预热预算（毫秒）；未启用或失败返回 -1
     */
    public int evictEmbedding() {
        if (!props.isEvictEmbeddingOnPressure()) {
            return -1;
        }
        if (!evictor.unloadEmbedding()) {
            return -1;
        }
        probe.refreshAsync();
        return props.getEmbeddingRewarmMs();
    }

    public boolean isGpuGateEnabled() {
        return props.isEnabled();
    }

    /**
     * 拒绝原因；null = 放行。包内可见便于单测直接验证。
     *
     * <p><b>两段口径（S41-P1）</b>：
     * <ul>
     *   <li>模型未装载 → 装载前阈值 {@code max(requiredMib, min-free-vram-mib)}（rerank=3400），
     *       防止 embedding 常驻时硬塞；</li>
     *   <li>模型已装载 → 只看安全下限 {@code app.gpu.post-load-min-free-vram-mib}（默认 800），只防 OOM，
     *       否则装载后 free 2329 &lt; 3400 会导致「只能跑第一次」。</li>
     * </ul></p>
     */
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

    /** WARN 里区分两条分支：true / false / unknown（老侧车未报）。 */
    private static String modelLoadedLabel(GpuSnapshot snapshot) {
        if (snapshot == null || snapshot.modelLoaded() == null) {
            return "unknown";
        }
        return snapshot.modelLoaded() ? "true" : "false";
    }

    private void warnThrottled(String purpose, String reason, GpuSnapshot snapshot, int requiredMib) {
        long now = clock.getAsLong();
        Long previous = lastWarnAt.putIfAbsent(reason, now);
        if (previous != null) {
            if (now - previous < WARN_THROTTLE_MS) {
                return;
            }
            lastWarnAt.put(reason, now);
        }
        log.warn("GPU 仲裁拒绝 purpose={} reason={} device={} freeMib={} threshold={} modelLoaded={}",
                purpose, reason, snapshot == null || snapshot.device() == null ? "unknown" : snapshot.device(),
                snapshot == null || snapshot.freeMib() == null ? "unknown" : snapshot.freeMib(),
                snapshot == null ? Math.max(requiredMib, props.getMinFreeVramMib())
                        : threshold(snapshot, requiredMib),
                modelLoadedLabel(snapshot));
    }
}