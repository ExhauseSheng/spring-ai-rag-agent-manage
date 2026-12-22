package com.example.ragagent.manage.admin.gpu;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import com.example.ragagent.manage.admin.retrieval.RetrievalProperties;

import jakarta.annotation.PreDestroy;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 显卡探测（P1.2-S41）：后台守护线程定时刷新，请求路径只读内存快照。
 *
 * <p><b>判定顺序</b>：宿主 nvidia-smi（1000 ms 超时）＋ sidecar {@code /health}
 * （800 ms 超时，自报 device/dtype/cuda_available/free_mib）。sidecar 自报是设备权威；
 * 两者都失败也不会抛到业务，快照标记 down/unknown，由 {@link GpuBudgetGuard} 拒绝。
 * 探测线程在启动完成后才调度（不阻塞启动），nvidia-smi 不分配显存。</p>
 *
 * <p><b>浏览器路径零开销</b>：{@link #snapshot()} 只读 volatile；{@link #refreshAsync()}
 * 受 probe-cache-ms 去重 + 单飞标志保护，探测开销全部留在后台线程。</p>
 */
@Component
public class GpuProbe implements GpuProbeSource {

    private static final Logger log = LoggerFactory.getLogger(GpuProbe.class);

    private final GpuProperties props;
    private final String sidecarEndpoint;
    private final ObjectMapper mapper;
    private final HostVramProbe hostVramProbe;
    private final LongSupplier clock;
    private final HttpClient http;
    private final ScheduledExecutorService executor;
    private final AtomicBoolean refreshing = new AtomicBoolean(false);
    private final AtomicLong lastProbeStartMs = new AtomicLong(0L);

    private volatile GpuSnapshot snapshot = GpuSnapshot.unknown();

    @Autowired
    public GpuProbe(GpuProperties props, RetrievalProperties retrievalProps,
                    ObjectMapper mapper, HostVramProbe hostVramProbe) {
        this(props, retrievalProps, mapper, hostVramProbe, System::currentTimeMillis);
    }

    GpuProbe(GpuProperties props, RetrievalProperties retrievalProps,
             ObjectMapper mapper, HostVramProbe hostVramProbe, LongSupplier clock) {
        this.props = props;
        this.sidecarEndpoint = retrievalProps.getRerank().getEndpoint();
        this.mapper = mapper;
        this.hostVramProbe = hostVramProbe;
        this.clock = clock;
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(Math.min(500, props.getHealthTimeoutMs())))
                .build();
        this.executor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "gpu-probe");
            t.setDaemon(true);
            return t;
        });
    }

    /** 启动完成后异步调度首次探测；app.gpu.enabled=false 时完全不探测。 */
    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        if (!props.isEnabled()) {
            snapshot = GpuSnapshot.disabled();
            log.info("app.gpu.enabled=false：显卡探测与仲裁关闭（一键回滚语义）");
            return;
        }
        executor.scheduleWithFixedDelay(this::refreshQuietly, 0L, props.getProbeCacheMs(),
                TimeUnit.MILLISECONDS);
        log.info("显卡探测已启动：sidecar={} 刷新间隔={}ms 准入阈值={}MiB",
                sidecarEndpoint, props.getProbeCacheMs(), props.getMinFreeVramMib());
    }

    @Override
    public GpuSnapshot snapshot() {
        return snapshot;
    }

    @Override
    public void refreshAsync() {
        if (!props.isEnabled()) {
            return;
        }
        long now = clock.getAsLong();
        long last = lastProbeStartMs.get();
        if (last > 0 && now - last < props.getProbeCacheMs()) {
            return;
        }
        if (!refreshing.compareAndSet(false, true)) {
            return;
        }
        lastProbeStartMs.set(now);
        try {
            executor.execute(() -> {
                try {
                    probeNow();
                } catch (Exception e) {
                    log.warn("显卡探测失败（沿用上次快照）reason={}", e.getMessage());
                } finally {
                    refreshing.set(false);
                }
            });
        } catch (RejectedExecutionException e) {
            refreshing.set(false);
        }
    }

    private void refreshQuietly() {
        if (!props.isEnabled()) {
            return;
        }
        try {
            probeNow();
        } catch (Exception e) {
            log.warn("显卡探测失败（沿用上次快照）reason={}", e.getMessage());
        }
    }

    @Override
    public GpuSnapshot refreshNow() {
        return probeNow();
    }

    /** 同步探测一次（仅供后台线程/单测）；请求路径禁止调用。 */
    GpuSnapshot probeNow() {
        long now = clock.getAsLong();
        Health health = fetchHealth();
        Integer hostFree = hostVramProbe.freeMib();
        GpuSnapshot next = new GpuSnapshot(true, now, health.up(),
                health.up() ? health.device() : "unknown",
                health.dtype(), health.cudaAvailable(), health.freeMib(), hostFree,
                health.modelLoaded(), health.detail());
        this.snapshot = next;
        this.lastProbeStartMs.set(now);
        return next;
    }

    private Health fetchHealth() {
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(sidecarEndpoint + "/health"))
                    .timeout(Duration.ofMillis(props.getHealthTimeoutMs()))
                    .GET()
                    .build();
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                return Health.down("sidecar HTTP " + response.statusCode());
            }
            JsonNode node = mapper.readTree(response.body());
            Integer freeMib = null;
            JsonNode free = node.get("free_mib");
            if (free != null && !free.isNull() && free.isNumber()) {
                freeMib = free.asInt();
            }
            Boolean cudaAvailable = null;
            JsonNode cuda = node.get("cuda_available");
            if (cuda != null && !cuda.isNull() && cuda.isBoolean()) {
                cudaAvailable = cuda.asBoolean();
            }
            Boolean modelLoaded = null;
            JsonNode loaded = node.get("model_loaded");
            if (loaded != null && !loaded.isNull() && loaded.isBoolean()) {
                modelLoaded = loaded.asBoolean();
            }
            String device = node.path("device").asText("unknown");
            String dtype = node.hasNonNull("dtype") ? node.get("dtype").asText() : null;
            return new Health(true, device, dtype, cudaAvailable, freeMib, modelLoaded, "ok");
        } catch (Exception e) {
            // 连接拒绝 / 超时 / JSON 解析失败：一律判 down，绝不抛到业务线程
            return Health.down(e.getClass().getSimpleName());
        }
    }

    @PreDestroy
    public void shutdown() {
        executor.shutdownNow();
    }

    private record Health(boolean up, String device, String dtype, Boolean cudaAvailable,
                          Integer freeMib, Boolean modelLoaded, String detail) {
        static Health down(String detail) {
            return new Health(false, "unknown", null, null, null, null, detail);
        }
    }
}