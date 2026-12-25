package com.example.ragagent.manage.admin.ocr;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

/**
 * OCR 启动前置校验（P1.2-S39，fail fast）。
 *
 * <p>1) {@code app.ocr.enabled=true && app.ocr.evict-embedding=false} → 启动失败：
 * OCR 必须能驱逐 embedding，否则永远排不上显存，不能静默降级成“永不生效”。</p>
 *
 * <p>2) 8020 已被占用 → 启动失败：多半是上次崩溃/强杀留下的 Paddle 侧车（占 3214MiB）；
 * 盲目复用或静默占用都不允许，提示运维手动结束。仅在 OCR 开启时探测——
 * 关闭 OCR 的部署不得被一个残留进程拦住启动。</p>
 *
 * <p><b>D4 fail-fast 时序</b>：原实现是 {@code ApplicationRunner}，在 Tomcat 已 bind
 * 并接请求之后才校验（实测 86ms–5.1s 的服务窗口，窗口内校验处于 fail-open）。
 * 改为 {@link SmartLifecycle}：Spring {@code DefaultLifecycleProcessor} 用 {@code TreeMap}
 * 按 phase <b>升序</b> 成组启动 —— <b>phase 小的先 start</b>。Boot 4 的真实常量：
 * {@code WebServerStartStopLifecycle} = {@code Integer.MAX_VALUE - 2048}，
 * {@code WebServerGracefulShutdownLifecycle} = {@code Integer.MAX_VALUE - 1024}；
 * 因此本 bean 取 {@link #PHASE} = {@code Integer.MAX_VALUE - 4096}（<b>小于</b> MAX-2048），
 * 才能先于 Web 服务器完成校验。{@link #start()} 抛异常会让上下文 refresh 失败
 * （应用不进入可服务状态），绝不吞成 warn 继续启动。</p>
 */
@Component
public class OcrStartupValidator implements SmartLifecycle {

    /**
     * 升序启动 ⇒ 必须比 {@code WebServerStartStopLifecycle}（Boot 4 = {@code MAX_VALUE - 2048}）
     * 小，才在 Tomcat bind 之前完成校验；取 {@code MAX_VALUE - 4096}。
     * {@code WebServerGracefulShutdownLifecycle} = {@code MAX_VALUE - 1024}，同样晚于本 bean。
     */
    static final int PHASE = Integer.MAX_VALUE - 4096;

    private static final Logger log = LoggerFactory.getLogger(OcrStartupValidator.class);

    private volatile boolean running;

    static final String EVICT_DISABLED_MESSAGE =
            "OCR 必须能驱逐 embedding（app.ocr.evict-embedding=true），否则永远排不上显存";
    static final String PORT_OCCUPIED_MESSAGE =
            "检测到残留 OCR 侧车（端口 %d），请先手动结束后再启动";

    private final OcrProperties props;

    public OcrStartupValidator(OcrProperties props) {
        this.props = props;
    }

    @Override
    public void start() {
        if (!props.isEnabled()) {
            // OCR 关闭的部署不做端口探测（残留侧车不得拦住启动）
            running = true;
            return;
        }
        if (!props.isEvictEmbedding()) {
            throw new IllegalStateException(EVICT_DISABLED_MESSAGE);
        }
        assertPortFree(props.getPort());
        running = true;
    }

    @Override
    public void stop() {
        running = false;
    }

    @Override
    public void stop(Runnable callback) {
        stop();
        callback.run();
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    @Override
    public int getPhase() {
        return PHASE;
    }

    @Override
    public boolean isAutoStartup() {
        // SmartLifecycle 默认即 true；显式写出，防止将来模板方法把默认值改掉后静默不执行校验
        return true;
    }

    private void assertPortFree(int port) {
        if (tryBind(port)) {
            return;
        }
        Path pidFile = OcrPidFile.path(port).toAbsolutePath();
        // 先认领再报错：Kill -9 遗留的自家 sidecar 允许回收；别人的进程绝不碰。
        Optional<OcrPidFile.Entry> entry = OcrPidFile.read(port);
        if (entry.isPresent() && isOwnOrphan(entry.get(), port)) {
            OcrPidFile.Entry own = entry.get();
            log.warn("检测到自家 OCR 孤儿（v2 PID 文件 + /health 匹配 port={} pid={}），回收后继续启动",
                    port, own.pid());
            killOwnOrphanTree(own.pid());
            OcrPidFile.delete(port);
            if (awaitPortFree(port, 5000L)) {
                return;
            }
            log.warn("自家 OCR 孤儿回收后端口 {} 仍未释放（回收失败）：pid={} 文件={}，"
                            + "人工处理：taskkill /PID {} /F",
                    port, own.pid(), pidFile, own.pid());
            throw new IllegalStateException(String.format(PORT_OCCUPIED_MESSAGE, port) + "（回收失败）");
        }
        if (entry.isPresent()) {
            OcrPidFile.Entry unverified = entry.get();
            log.warn("端口 {} 被占用，但 PID 文件不可信/不匹配：pid={} 文件={}，不回收。"
                            + "人工处理：taskkill /PID {} /F，或删除该 PID 文件",
                    port, unverified.pid(), pidFile, unverified.pid());
        } else {
            log.warn("端口 {} 被占用，且无可信的 v2 PID 文件（{}），不回收。"
                            + "人工处理：netstat -ano | findstr :{} 找到 PID 后 taskkill /PID <pid> /F",
                    port, pidFile, port);
        }
        throw new IllegalStateException(String.format(PORT_OCCUPIED_MESSAGE, port));
    }

    /**
     * 回收自家进程树：先堵后杀——{@code destroy()} 给 500ms 优雅退出，未死再
     * {@code destroyForcibly()}；随后对杀前快照的 descendants 逐个强杀（父死后再取
     * descendants 可能已被父进程摘除，所以必须先快照）。仅在全满足四条认领条件后调用。
     */
    private static void killOwnOrphanTree(long pid) {
        ProcessHandle.of(pid).ifPresent(parent -> {
            List<ProcessHandle> descendants = parent.descendants().toList();
            parent.destroy();
            long deadline = System.currentTimeMillis() + 500L;
            while (parent.isAlive() && System.currentTimeMillis() < deadline) {
                try {
                    Thread.sleep(50L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            if (parent.isAlive()) {
                parent.destroyForcibly();
            }
            descendants.forEach(ProcessHandle::destroyForcibly);
        });
    }

    private static boolean tryBind(int port) {
        try (ServerSocket socket = new ServerSocket()) {
            socket.setReuseAddress(false);
            socket.bind(new InetSocketAddress("127.0.0.1", port));
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private boolean awaitPortFree(int port, long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        long start = System.currentTimeMillis();
        int attempt = 0;
        while (System.currentTimeMillis() < deadline) {
            if (tryBind(port)) {
                return true;
            }
            attempt++;
            log.info("等待端口 {} 释放 attempt={} elapsed={}ms remaining={}ms",
                    port, attempt, System.currentTimeMillis() - start,
                    Math.max(0L, deadline - System.currentTimeMillis()));
            try {
                Thread.sleep(100L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return tryBind(port);
    }

    /**
     * 四条件全满足才认自家：v2 格式/port、pid 存活且 startInstant 差≤2s、
     * scriptPath 等于当前配置、/health 返回 200 且含四个键。任一失败必须 fail-closed。
     */
    boolean isOwnOrphan(OcrPidFile.Entry entry, int port) {
        if (entry.schemaVersion() != OcrPidFile.SCHEMA || entry.port() != port) {
            return false;
        }
        Optional<ProcessHandle> handle = ProcessHandle.of(entry.pid()).filter(ProcessHandle::isAlive);
        if (handle.isEmpty()) {
            return false;
        }
        ProcessHandle process = handle.get();
        long actualStart = process.info().startInstant()
                .map(java.time.Instant::toEpochMilli).orElse(-1L);
        if (actualStart <= 0 || Math.abs(actualStart - entry.startEpochMillis()) > 2000L) {
            return false;
        }
        String configured = normalizeScript(props.getScriptPath());
        String recorded = normalizeScript(entry.scriptPath());
        if (recorded.isEmpty() || !configured.equals(recorded)) {
            return false;
        }
        // 第 4 条：功能身份 = /health 返回 200 且含四个键（只验键，不验值；loading 也允许回收）
        return healthLooksLikeOcrSidecar(port);
    }

    /**
     * 只验键存在，不验值（model_loaded 可 false）；2.5s 超时 × 最多 2 次。
     * 不依赖 ProcessHandle.commandLine（JVM 在 Windows 恒空）。
     */
    private boolean healthLooksLikeOcrSidecar(int port) {
        for (int attempt = 1; attempt <= 2; attempt++) {
            try {
                java.net.http.HttpClient http = java.net.http.HttpClient.newBuilder()
                        .connectTimeout(java.time.Duration.ofMillis(500)).build();
                java.net.http.HttpRequest req = java.net.http.HttpRequest.newBuilder(
                                java.net.URI.create("http://127.0.0.1:" + port + "/health"))
                        .timeout(java.time.Duration.ofMillis(2500)).GET().build();
                java.net.http.HttpResponse<String> resp = http.send(req,
                        java.net.http.HttpResponse.BodyHandlers.ofString());
                if (resp.statusCode() == 200) {
                    tools.jackson.databind.JsonNode node = new tools.jackson.databind.ObjectMapper()
                            .readTree(resp.body());
                    if (node.has("status") && node.has("device")
                            && node.has("cuda_available") && node.has("model_loaded")) {
                        return true;
                    }
                }
            } catch (Exception ignored) {
                // 不应答/超时 → 不是可确认的 OCR 侧车
            }
        }
        return false;
    }

    private static String normalizeScript(String script) {
        if (script == null) {
            return "";
        }
        return Path.of(script).toAbsolutePath().normalize().toString().replace('\\', '/');
    }
}
