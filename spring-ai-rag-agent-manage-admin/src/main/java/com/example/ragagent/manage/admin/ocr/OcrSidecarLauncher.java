package com.example.ragagent.manage.admin.ocr;

import java.io.File;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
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
 * 这里负责起进程、轮询 {@code /health} 的 {@code device_verified}（P2：只认“有 GPU 使用
 * 证据”的 verified 字段；加载前一律 unknown，不拿 {@code device/cuda_available} 猜）——
 * 只有 {@code device_verified=cuda && model_loaded=true} 才就绪；unknown 加载完成、
 * cpu、load_error 一律 fail 并 kill。P2 起启动前还校验 python/cuDNN/script 环境，
 * 缺失直接 {@code OCR_SIDECAR_ENV_INVALID} fail-fast。</p>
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

    /** 启动前已校验的子进程环境（python/script/cuDNN 均为绝对路径）。 */
    public record SidecarEnv(String python, String script, String cudnnDir) {
    }

    enum HealthVerdict { WAIT, READY, FAIL }

    record HealthDecision(HealthVerdict verdict, String reason, String deviceVerified) {
        static HealthDecision wait(String verified) {
            return new HealthDecision(HealthVerdict.WAIT, "waiting", verified);
        }

        static HealthDecision ready(String verified) {
            return new HealthDecision(HealthVerdict.READY, null, verified);
        }

        static HealthDecision fail(String reason, String verified) {
            return new HealthDecision(HealthVerdict.FAIL, reason, verified);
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
        while (System.currentTimeMillis() < deadline) {
            if (!process.isAlive()) {
                stopProcess();
                return LaunchResult.failed("OCR 侧车启动失败（进程退出 code="
                        + process.exitValue() + "）");
            }
            JsonNode health = fetchHealth();
            if (health != null) {
                String verified = verifiedFrom(health);
                boolean loaded = health.path("model_loaded").asBoolean(false);
                String loadError = health.path("load_error").asText("");
                HealthDecision decision = evaluateHealth(verified, loaded, loadError);
                if (decision.verdict() == HealthVerdict.FAIL) {
                    stopProcess();
                    log.warn("OCR 侧车设备校验失败 device_verified={} reason={}",
                            decision.deviceVerified(), decision.reason());
                    return LaunchResult.failed(decision.reason());
                }
                if (decision.verdict() == HealthVerdict.READY) {
                    log.info("OCR 侧车就绪 device_verified={} pid={}",
                            decision.deviceVerified(), process.pid());
                    return LaunchResult.ok();
                }
            }
            sleep(200L);
        }
        stopProcess();
        return LaunchResult.failed("OCR 侧车启动失败（"
                + props.getStartupTimeoutMs() + "ms 未就绪）");
    }

    /**
     * 从 health 取“已验证设备”：**只认 `device_verified`**；缺失一律 unknown。
     * `device` 仍保留在响应里给旧读者，但旧侧车的 `device` 会撒谎，不能拿来判就绪。
     */
    static String verifiedFrom(JsonNode health) {
        String verified = health.path("device_verified").asText(null);
        return verified == null || verified.isBlank() ? "unknown" : verified;
    }

    /**
     * 就绪判定（纯函数，单测覆盖）：只有 `device_verified=cuda` 且 `model_loaded=true`
     * 才 READY；unknown 加载完成也必须 FAIL（无 GPU 使用证据）；cpu 立即 FAIL。
     */
    static HealthDecision evaluateHealth(String deviceVerified, boolean modelLoaded, String loadError) {
        if (loadError != null && !loadError.isBlank()) {
            return HealthDecision.fail("OCR 侧车模型加载失败：" + truncate(loadError),
                    normalizeVerified(deviceVerified));
        }
        String verified = normalizeVerified(deviceVerified);
        if ("cpu".equals(verified)) {
            return HealthDecision.fail("设备校验失败 device_verified=cpu（拒绝 CPU 回退）", verified);
        }
        if (modelLoaded) {
            if ("cuda".equals(verified)) {
                return HealthDecision.ready(verified);
            }
            return HealthDecision.fail(
                    "设备校验失败 device_verified=unknown（无 GPU 使用证据，拒绝就绪）", verified);
        }
        return HealthDecision.wait(verified);
    }

    private static String normalizeVerified(String value) {
        String v = value == null ? "unknown" : value.trim().toLowerCase(Locale.ROOT);
        return "cuda".equals(v) || "cpu".equals(v) ? v : "unknown";
    }

    /** P6：固定目录必须齐全的 10 个 DLL（缺哪个就点名哪个）。 */
    static final List<String> REQUIRED_CUDNN_DLLS = List.of(
            "cublas64_12.dll",
            "cublasLt64_12.dll",
            "cudnn64_9.dll",
            "cudnn_adv64_9.dll",
            "cudnn_cnn64_9.dll",
            "cudnn_engines_precompiled64_9.dll",
            "cudnn_engines_runtime_compiled64_9.dll",
            "cudnn_graph64_9.dll",
            "cudnn_heuristic64_9.dll",
            "cudnn_ops64_9.dll");

    /**
     * 启动前校验并固化子进程环境：python 必须是非空绝对路径且存在；cuDNN 目录必须存在
     * 且 10 个 DLL 齐全；脚本必须存在。任一缺失 → 抛
     * {@code OCR_SIDECAR_ENV_INVALID:...}（可 grep），不再让子进程静默跳过 cuDNN。
     *
     * <p>目录优先级：显式 {@code app.ocr.cudnn-dir}/{@code OCR_CUDNN_DIR}/{@code --cudnn-dir}
     * 最高；未配置时用 {@code cudnnDefaultDir}（默认 D:/Models/paddle-cuda-libs，可配）。
     * **绝不回落到 %TEMP%**：Windows 存储感知会清理临时目录。</p>
     */
    static SidecarEnv resolveEnv(String pythonPath, String cudnnDir, String cudnnDefaultDir,
                                 String scriptPath) {
        String code = "OCR_SIDECAR_ENV_INVALID";
        if (pythonPath == null || pythonPath.isBlank()) {
            throw new IllegalStateException(code
                    + "：app.ocr.python-path 为空，必须显式配置 Paddle GPU venv 的 python 绝对路径");
        }
        Path python = Paths.get(pythonPath);
        if (!python.isAbsolute()) {
            throw new IllegalStateException(code + "：python-path 必须是绝对路径：" + pythonPath);
        }
        python = python.normalize();
        if (!Files.isRegularFile(python)) {
            throw new IllegalStateException(code + "：python 不存在：" + python);
        }
        String rawCudnn = (cudnnDir == null || cudnnDir.isBlank()) ? cudnnDefaultDir : cudnnDir;
        if (rawCudnn == null || rawCudnn.isBlank()) {
            throw new IllegalStateException(code + "：cudnn-dir 未配置且默认目录为空");
        }
        Path cudnn = Paths.get(rawCudnn).toAbsolutePath().normalize();
        if (!Files.isDirectory(cudnn)) {
            throw new IllegalStateException(code + "：cuDNN 目录不存在：" + cudnn);
        }
        for (String dll : REQUIRED_CUDNN_DLLS) {
            if (!Files.isRegularFile(cudnn.resolve(dll))) {
                throw new IllegalStateException(code + "：cuDNN 目录缺少 " + dll + "：" + cudnn);
            }
        }
        Path script = Paths.get(scriptPath == null ? "" : scriptPath).toAbsolutePath().normalize();
        if (!Files.isRegularFile(script)) {
            throw new IllegalStateException(code + "：script-path 不存在：" + script);
        }
        return new SidecarEnv(python.toString(), script.toString(), cudnn.toString());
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
        SidecarEnv env = resolveEnv(props.getPythonPath(), props.getCudnnDir(),
                props.getCudnnDefaultDir(), props.getScriptPath());
        List<String> cmd = new ArrayList<>();
        cmd.add(env.python());
        cmd.add(env.script());
        cmd.add("--port");
        cmd.add(String.valueOf(props.getPort()));
        cmd.add("--device");
        cmd.add(device);
        // 显式传给子进程（含 --cudnn-dir，日志/命令行可直接 grep）
        cmd.add("--cudnn-dir");
        cmd.add(env.cudnnDir());
        // P5 父进程看门狗契约：CLI + env 双通道传 JVM PID；stub 拉真实解释器时由 stub
        // 把自己的 PID 再传给子进程（见 tools/ocr/parent_watchdog_harness.py）。
        long parentPid = ProcessHandle.current().pid();
        cmd.add("--parent-pid");
        cmd.add(String.valueOf(parentPid));
        ProcessBuilder pb = new ProcessBuilder(cmd);
        Map<String, String> childEnv = pb.environment();
        childEnv.put("OCR_CUDNN_DIR", env.cudnnDir());
        childEnv.put("OCR_PARENT_PID", String.valueOf(parentPid));
        childEnv.put("PYTHONUNBUFFERED", "1");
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