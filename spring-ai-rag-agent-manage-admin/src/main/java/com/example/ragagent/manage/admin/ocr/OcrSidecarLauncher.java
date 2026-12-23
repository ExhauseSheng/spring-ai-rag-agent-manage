package com.example.ragagent.manage.admin.ocr;

import java.io.File;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.example.ragagent.manage.admin.gpu.HostVramProbe;

import jakarta.annotation.PreDestroy;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * OCR 侧车进程管理器（P1.2-S39）：按租约起停子进程，并在起来后做设备校验。
 *
 * <p><b>准入与健康分离</b>：能否开跑由 {@code GpuBudgetGuard(OCR)} 只看宿主显存决定；
 * 这里负责起进程、用<b>一次</b> {@code /health} 校验 {@code device/cuda_available}——
 * 不等待 {@code model_loaded} 才判 CPU（CPU 初始化要几十秒，FAILED 不能迟 30s+）；
 * 只有 CUDA 分支才继续等 {@code model_loaded=true} 确认就绪。</p>
 *
 * <p>进程退出是 Paddle 显存归还的唯一确定手段；{@link #stopAndAwaitFree()} 轮询
 * hostFree ≥ {@code embedding-floor-mib=3400}（3108 + 9.4%）后才允许重暖。</p>
 */
@Component
public class OcrSidecarLauncher {

    private static final Logger log = LoggerFactory.getLogger(OcrSidecarLauncher.class);

    public record LaunchResult(boolean ready, String reason) {
        public static LaunchResult ok() {
            return new LaunchResult(true, null);
        }

        public static LaunchResult failed(String reason) {
            return new LaunchResult(false, reason);
        }
    }

    private final OcrProperties props;
    private final ObjectMapper mapper;
    private final HostVramProbe hostVramProbe;
    private final HttpClient http;
    private final AtomicReference<Process> current = new AtomicReference<>();

    public OcrSidecarLauncher(OcrProperties props, ObjectMapper mapper, HostVramProbe hostVramProbe) {
        this.props = props;
        this.mapper = mapper;
        this.hostVramProbe = hostVramProbe;
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(500))
                .build();
    }

    /** 生产入口：CUDA 侧车。 */
    public LaunchResult startAndWait() {
        return startAndWait("cuda");
    }

    /** 验收入口允许 {@code cpu}：用于证明设备校验会立即 kill（绝不允许线上 CPU OCR）。 */
    public LaunchResult startAndWait(String device) {
        if (current.get() != null && current.get().isAlive()) {
            return LaunchResult.failed("OCR 侧车已在运行");
        }
        Process process;
        try {
            process = newProcess(device);
        } catch (Exception e) {
            return LaunchResult.failed("OCR 侧车启动失败：" + e.getMessage());
        }
        current.set(process);
        // v2：startEpochMillis 用真实 startInstant（不能用 currentTimeMillis，否则校验自卡）
        long startEpoch = process.toHandle().info().startInstant()
                .map(java.time.Instant::toEpochMilli).orElse(-1L);
        if (startEpoch > 0) {
            OcrPidFile.write(props.getPort(), process.pid(), startEpoch, props.getScriptPath());
        } else {
            log.warn("OCR 侧车 startInstant 不可读，未写 PID 文件（孤儿将只能人工清理）");
        }
        long deadline = System.currentTimeMillis() + props.getStartupTimeoutMs();
        String lastLoadError = null;
        while (System.currentTimeMillis() < deadline) {
            if (!process.isAlive()) {
                stopProcess();
                String suffix = lastLoadError == null ? "" : "：" + truncate(lastLoadError);
                return LaunchResult.failed("OCR 侧车启动失败（进程退出 code="
                        + process.exitValue() + "）" + suffix);
            }
            JsonNode health = fetchHealth();
            if (health != null) {
                String dev = health.path("device").asText("unknown");
                boolean cuda = health.path("cuda_available").asBoolean(false);
                String loadError = health.path("load_error").asText("");
                if (!loadError.isBlank()) {
                    lastLoadError = loadError;
                }
                // A5：每次 /health 都校验实际设备（侧车可能在 import paddle 后才得知真实 device；
                // 一旦发现 Paddle 回退 CPU 立即 kill，绝不等 model_loaded=true）。
                // device=unknown 表示侧车已起但 Paddle 还没 import 完（首个 /health 的初值），
                // 允许等待；一旦实际设备非 cuda 或 cuda_available=false，立即 kill。
                if (!cuda || (!"cuda".equalsIgnoreCase(dev) && !"unknown".equalsIgnoreCase(dev))) {
                    stopProcess();
                    log.warn("OCR 侧车设备校验失败 device={} cudaAvailable={}（不退回 CPU）",
                            dev, cuda);
                    return LaunchResult.failed("显卡不可用（未回退 CPU）");
                }
                // 模型加载失败立即失败：不要把 DependencyError/OOM 埋成 30s 后的“启动失败”
                if (loadError != null && !loadError.isBlank()) {
                    stopProcess();
                    log.warn("OCR 侧车模型加载失败：{}", loadError);
                    return LaunchResult.failed("OCR 侧车模型加载失败：" + truncate(loadError));
                }
                if ("cuda".equalsIgnoreCase(dev) && health.path("model_loaded").asBoolean(false)) {
                    log.info("OCR 侧车就绪 device={} pid={}", dev, process.pid());
                    return LaunchResult.ok();
                }
            }
            sleep(200L);
        }
        stopProcess();
        String suffix = lastLoadError == null ? "" : "：" + truncate(lastLoadError);
        return LaunchResult.failed("OCR 侧车启动失败（"
                + props.getStartupTimeoutMs() + "ms 未就绪）" + suffix);
    }

    /**
     * 结束侧车并等待显存归还（hostFree ≥ embedding-floor-mib=3400，≤5s）。
     *
     * @return true=已归还，可以重暖；false=超时（调用方 WARN 并跳过重暖，不阻塞）
     */
    public boolean stopAndAwaitFree() {
        Process process = current.getAndSet(null);
        if (process != null && process.isAlive()) {
            process.destroyForcibly();
            try {
                process.waitFor(2, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        // 正常释放路径也删 PID 文件（@PreDestroy 走 stopProcess 同样会删）
        OcrPidFile.delete(props.getPort());
        long deadline = System.currentTimeMillis() + props.getFreeRestoreTimeoutMs();
        while (System.currentTimeMillis() < deadline) {
            Integer free = hostVramProbe.freeMib();
            if (free != null && free >= props.getEmbeddingFloorMib()) {
                return true;
            }
            sleep(100L);
        }
        log.warn("OCR 侧车退出后显存未在 {}ms 内归还到 {}MiB（跳过重暖，等在线请求自然冷启）",
                props.getFreeRestoreTimeoutMs(), props.getEmbeddingFloorMib());
        return false;
    }

    public boolean isRunning() {
        Process p = current.get();
        return p != null && p.isAlive();
    }

    @PreDestroy
    public void shutdown() {
        stopProcess();
    }

    private Process newProcess(String device) throws Exception {
        List<String> cmd = new ArrayList<>();
        String python = props.getPythonPath();
        cmd.add(python == null || python.isBlank() ? "python" : python);
        cmd.add(props.getScriptPath());
        cmd.add("--port");
        cmd.add(String.valueOf(props.getPort()));
        cmd.add("--device");
        cmd.add(device);
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(true);
        File target = new File("target");
        if (target.isDirectory()) {
            pb.redirectOutput(ProcessBuilder.Redirect.appendTo(
                    new File(target, "ocr-sidecar-" + props.getPort() + ".log")));
        } else {
            pb.redirectOutput(ProcessBuilder.Redirect.INHERIT);
        }
        return pb.start();
    }

    private JsonNode fetchHealth() {
        try {
            HttpRequest request = HttpRequest.newBuilder(
                            URI.create(props.getEndpoint() + "/health"))
                    .timeout(Duration.ofMillis(props.getHealthTimeoutMs()))
                    .GET()
                    .build();
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                return null;
            }
            return mapper.readTree(response.body());
        } catch (Exception e) {
            return null;
        }
    }

    private void stopProcess() {
        Process process = current.getAndSet(null);
        if (process != null && process.isAlive()) {
            process.destroyForcibly();
        }
        OcrPidFile.delete(props.getPort());
    }

    private static String truncate(String s) {
        if (s == null) {
            return null;
        }
        return s.length() <= 500 ? s : s.substring(0, 500);
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}