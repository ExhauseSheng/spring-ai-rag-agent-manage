package com.example.ragagent.manage.admin.gpu;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import com.example.ragagent.manage.admin.ocr.OcrProperties;

/**
 * 显存仲裁器（P1.2-S41 / P1.2-S39）：按<b>用途</b>裁定准入与驱逐。
 *
 * <p><b>RERANK</b>：沿用 S41 两段口径——未装载 `max(required,min-free)`；已装载（侧车
 * `model_loaded=true`）只看 `post-load-min-free-vram-mib`（默认 800）。</p>
 *
 * <p><b>OCR</b>：OCR 每次都要新起进程申请 3214MiB，装载后地板不适用，永远走装载前语义
 * `max(required,min-free)`；且准入只看<b>宿主</b>显存（OCR 侧车由应用起，准入时必然不在），
 * 不依赖 rerank 侧车的 `sidecar_up/device`。若 rerank 侧车在跑（启动中或已装载），
 * 直接给 `rerank_sidecar_occupied`，提示运维先停 sidecar。</p>
 *
 * <p><b>阈值注释（禁止后人“统一”）</b>：OCR 准入 3514 = 3214（used 侧取大）+ 300 经验余量；
 * embedding 归还轮询 3400 = 3108 + 约 9.4%。两者用途不同，不可合并。</p>
 *
 * <p>{@code app.gpu.enabled=false} 时 {@link #tryAcquire(String, int)} 恒放行——一键回滚。
 * 旧签名全部保留并默认 {@link GpuPurpose#RERANK}。</p>
 */
@Component
public class GpuBudgetGuard {

    private static final Logger log = LoggerFactory.getLogger(GpuBudgetGuard.class);

    /** 单次 GPU rerank 实测占用（MiB，S41 实测）。仅用于「模型尚未装载」时的装载前准入。 */
    public static final int RERANK_REQUIRED_MIB = 3108;

    /** 库配置页展示：已开启但当前无可用显卡。 */
    public static final String RERANK_DISABLED_NO_GPU = "当前无可用显卡，精排不生效";

    /** OCR 侧车在跑（启动中/已装载）占用显卡时的可诊断原因。 */
    public static final String RERANK_SIDECAR_OCCUPIED = "rerank_sidecar_occupied";

    static final long WARN_THROTTLE_MS = 60_000L;

    private final GpuProperties props;
    private final GpuProbeRouter router;
    private final EmbeddingEvictor evictor;
    private final OcrProperties ocrProps;
    private final LongSupplier clock;
    private final Map<String, Long> lastWarnAt = new ConcurrentHashMap<>();

    /** 三参构造保留给既有测试/字段默认：RERANK 与 OCR 共用同一个探测桩。 */
    public GpuBudgetGuard(GpuProperties props, GpuProbeSource probe, EmbeddingEvictor evictor) {
        this(props, new GpuProbeRouter(probe, probe), evictor, new OcrProperties(),
                System::currentTimeMillis);
    }

    @Autowired
    public GpuBudgetGuard(GpuProperties props, GpuProbeRouter router, EmbeddingEvictor evictor,
                          OcrProperties ocrProps) {
        this(props, router, evictor, ocrProps, System::currentTimeMillis);
    }

    GpuBudgetGuard(GpuProperties props, GpuProbeSource probe, EmbeddingEvictor evictor,
                   LongSupplier clock) {
        this(props, new GpuProbeRouter(probe, probe), evictor, new OcrProperties(), clock);
    }

    /** 测试用：两个用途各自的探测桩 + 可注入时钟。 */
    GpuBudgetGuard(GpuProperties props, GpuProbeSource rerankProbe, GpuProbeSource ocrProbe,
                   EmbeddingEvictor evictor, LongSupplier clock) {
        this(props, new GpuProbeRouter(rerankProbe, ocrProbe), evictor, new OcrProperties(), clock);
    }

    /** 测试用：可注入 OCR 配置（evict-embedding 等）。 */
    GpuBudgetGuard(GpuProperties props, GpuProbeSource rerankProbe, GpuProbeSource ocrProbe,
                   EmbeddingEvictor evictor, OcrProperties ocrProps, LongSupplier clock) {
        this(props, new GpuProbeRouter(rerankProbe, ocrProbe), evictor, ocrProps, clock);
    }

    private GpuBudgetGuard(GpuProperties props, GpuProbeRouter router, EmbeddingEvictor evictor,
                           OcrProperties ocrProps, LongSupplier clock) {
        this.props = props;
        this.router = router;
        this.evictor = evictor;
        this.ocrProps = ocrProps;
        this.clock = clock;
    }

    /** 旧签名（默认 RERANK）：准入 + 结构化限流 WARN。 */
    public boolean tryAcquire(String purpose, int requiredMib) {
        return tryAcquire(GpuPurpose.RERANK, purpose, requiredMib);
    }

    /**
     * 按用途准入：拒绝时打结构化 WARN（同一 reason 60s 一次）。
     * OCR 的 free/threshold/modelLoaded 取自宿主快照与 rerank 快照，便于诊断。
     */
    public boolean tryAcquire(GpuPurpose gpuPurpose, String purpose, int requiredMib) {
        if (!props.isEnabled()) {
            return true;
        }
        if (gpuPurpose == GpuPurpose.OCR) {
            GpuSnapshot host = hostSnapshotForOcr();
            GpuSnapshot rerank = router.snapshot(GpuPurpose.RERANK);
            String reason = denyReasonOcr(host, rerank, requiredMib);
            if (reason == null) {
                return true;
            }
            warnThrottled(purpose, reason, deviceOf(host), hostFreeOf(host),
                    thresholdOcr(requiredMib), modelLoadedLabel(rerank));
            return false;
        }
        GpuSnapshot snapshot = router.snapshot(GpuPurpose.RERANK);
        String reason = denyReason(snapshot, requiredMib);
        if (reason == null) {
            return true;
        }
        warnThrottled(purpose, reason, deviceOf(snapshot), freeOf(snapshot),
                threshold(snapshot, requiredMib), modelLoadedLabel(snapshot));
        return false;
    }

    /** 旧签名：只读快照判定（不告警），默认 RERANK。 */
    public boolean allows(int requiredMib) {
        return allows(GpuPurpose.RERANK, requiredMib);
    }

    /** 按用途只读判定（不告警）；OCR 只看宿主 free + rerank 占用。 */
    public boolean allows(GpuPurpose gpuPurpose, int requiredMib) {
        if (!props.isEnabled()) {
            return true;
        }
        if (gpuPurpose == GpuPurpose.OCR) {
            return denyReasonOcr(hostSnapshotForOcr(),
                    router.snapshot(GpuPurpose.RERANK), requiredMib) == null;
        }
        return denyReason(router.snapshot(GpuPurpose.RERANK), requiredMib) == null;
    }

    /** 旧签名：请求路径补一条限流 WARN（默认 RERANK）。 */
    public void warnDenied(String purpose, int requiredMib) {
        warnDenied(GpuPurpose.RERANK, purpose, requiredMib);
    }

    /** 按用途补限流 WARN。 */
    public void warnDenied(GpuPurpose gpuPurpose, String purpose, int requiredMib) {
        if (!props.isEnabled()) {
            return;
        }
        if (gpuPurpose == GpuPurpose.OCR) {
            GpuSnapshot host = hostSnapshotForOcr();
            GpuSnapshot rerank = router.snapshot(GpuPurpose.RERANK);
            String reason = denyReasonOcr(host, rerank, requiredMib);
            if (reason != null) {
                warnThrottled(purpose, reason, deviceOf(host), hostFreeOf(host),
                        thresholdOcr(requiredMib), modelLoadedLabel(rerank));
            }
            return;
        }
        GpuSnapshot snapshot = router.snapshot(GpuPurpose.RERANK);
        String reason = denyReason(snapshot, requiredMib);
        if (reason != null) {
            warnThrottled(purpose, reason, deviceOf(snapshot), freeOf(snapshot),
                    threshold(snapshot, requiredMib), modelLoadedLabel(snapshot));
        }
    }

    /** 触发一次后台探测刷新（默认 RERANK；受 probe-cache-ms 节流、去重）。 */
    public void requestRefresh() {
        requestRefresh(GpuPurpose.RERANK);
    }

    public void requestRefresh(GpuPurpose purpose) {
        if (props.isEnabled()) {
            router.refreshAsync(purpose);
        }
    }

    /** 同步重探（后台 worker 用）；驱逐后必须用它拿真实 free，不能吃 30s 缓存。 */
    public GpuSnapshot refreshNow(GpuPurpose purpose) {
        return router.refreshNow(purpose);
    }

    /** 释放：只清语义标记，不释放显存（真正释放靠驱逐 embedding / 停 OCR 进程）。 */
    public void release() {
        // no-op：显存都在外部进程，JVM 内无占用需归还。
    }

    /** 旧签名：驱逐 embedding（默认 RERANK，受 evict-embedding-on-pressure）。 */
    public int evictEmbedding() {
        return evictEmbedding(GpuPurpose.RERANK);
    }

    /**
     * 按用途驱逐 embedding。
     *
     * <p>RERANK 受 {@code app.gpu.evict-embedding-on-pressure}（默认 false）；
     * OCR 受 {@code app.ocr.evict-embedding}（默认 true）——OCR 就是为批处理窗口设计的，
     * 不能沿用 rerank 的保守开关，否则默认路径下 OCR 永远拿不到显存。</p>
     *
     * @return 重新预热预算（毫秒）；未允许或失败 -1
     */
    public int evictEmbedding(GpuPurpose purpose) {
        boolean allowed = purpose == GpuPurpose.OCR
                ? ocrProps.isEvictEmbedding()
                : props.isEvictEmbeddingOnPressure();
        if (!allowed) {
            return -1;
        }
        if (!evictor.unloadEmbedding()) {
            return -1;
        }
        router.refreshAsync(purpose);
        return props.getEmbeddingRewarmMs();
    }

    public boolean isGpuGateEnabled() {
        return props.isEnabled();
    }

    /** 旧签名：RERANK 两段判定。null = 放行。包内可见便于单测。 */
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

    /**
     * OCR 准入判定（宿主 only，跳过 sidecar_up/require-device）。
     *
     * <p>A1：rerank 侧车只要 {@code sidecarUp=true}（启动中或已装载）就拒绝——它一定会吃掉
     * 3108，双方同时装载必然 OOM；原因必须可诊断，不能笼统 insufficient_vram。</p>
     */
    String denyReasonOcr(GpuSnapshot host, GpuSnapshot rerank, int requiredMib) {
        if (rerank != null && rerank.sidecarUp()) {
            return RERANK_SIDECAR_OCCUPIED;
        }
        // 区分“从未探测”和“探测过但无卡”：冷启动必须先 probe_pending → 由准入路径同步预热，
        // 否则 OcrGpuProbe 无调度器时会永久 host_gpu_unavailable（鸡生蛋死锁的另一种形态）。
        if (host == null || host.probedAtMs() == 0L) {
            return "probe_pending";
        }
        if (host.hostFreeMib() == null) {
            return "host_gpu_unavailable";
        }
        // OCR 准入 3514 = 3214（used 侧取大）+ 300 经验余量；与 embedding 归还 3400 不同用途。
        if (host.hostFreeMib() < thresholdOcr(requiredMib)) {
            // 已知取舍：不区分“真没显存”与“embedding 正占着、驱逐即可”（OCR 会走驱逐重试）；
            // 若将来要细分 embedding_resident，不能破坏既有锁测试对 insufficient_vram 的断言。
            return "insufficient_vram";
        }
        return null;
    }

    /**
     * OCR 宿主快照按需同步预热（仅 worker 线程调用）。
     *
     * <p>{@link OcrGpuProbe} 没有守护调度器；冷启动快照是 {@code unknown()}（probedAtMs=0）。
     * 准入时先同步跑一次 nvidia-smi（~50–100ms，不在请求线程），否则会永远 host_gpu_unavailable。</p>
     */
    private GpuSnapshot hostSnapshotForOcr() {
        GpuSnapshot host = router.snapshot(GpuPurpose.OCR);
        if (host == null || host.probedAtMs() == 0L) {
            return router.refreshNow(GpuPurpose.OCR);
        }
        return host;
    }

    /** 装载前按用途阈值；装载后只按安全下限（独立配置，默认 800；仅 RERANK）。 */
    private int threshold(GpuSnapshot snapshot, int requiredMib) {
        if (snapshot.modelIsLoaded()) {
            return props.getPostLoadMinFreeVramMib();
        }
        return Math.max(requiredMib, props.getMinFreeVramMib());
    }

    /**
     * OCR 永远按装载前口径：{@code requiredMib + margin}（3214+300=3514）与共用下限 3400 取大。
     * 调用方传 {@link OcrProperties#getRequiredMib()}，margin 由 guard 统一加。
     */
    private int thresholdOcr(int requiredMib) {
        return Math.max(requiredMib + ocrProps.getMarginMib(), props.getMinFreeVramMib());
    }

    private static String deviceOf(GpuSnapshot snapshot) {
        return snapshot == null || snapshot.device() == null ? "unknown" : snapshot.device();
    }

    private static Object freeOf(GpuSnapshot snapshot) {
        return snapshot == null || snapshot.freeMib() == null ? "unknown" : snapshot.freeMib();
    }

    private static Object hostFreeOf(GpuSnapshot snapshot) {
        return snapshot == null || snapshot.hostFreeMib() == null
                ? "unknown" : snapshot.hostFreeMib();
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
        // 节流 key 必须含 purpose：OCR 与 RERANK 的 insufficient_vram 不能共用同一个 60s 桶，
        // 否则 OCR 的可诊断拒因会被 RERANK 的告警吃掉。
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