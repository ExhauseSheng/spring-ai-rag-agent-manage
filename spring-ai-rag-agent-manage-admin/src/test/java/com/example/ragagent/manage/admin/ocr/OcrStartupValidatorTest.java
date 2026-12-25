package com.example.ragagent.manage.admin.ocr;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationContextException;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

/**
 * P1.2-S39 启动前置校验：evict=false fail fast；8020 残留只在 OCR 开启时拦截。
 *
 * <p>P4：所有子进程改用 Java 测试桩（Sleeper/HealthSleeper/OrphanParent），
 * 不再起临时 python；每个用例启动的进程统一登记，{@link #killAllSpawned()}
 * 无条件 kill（含 descendants）并断言无残留，正常失败/异常路径都不留孤儿。</p>
 */
class OcrStartupValidatorTest {

    private final List<Process> started = new ArrayList<>();
    private final List<Long> childPids = new ArrayList<>();

    @AfterEach
    void killAllSpawned() throws Exception {
        for (Process p : started) {
            killTree(p);
        }
        for (Long pid : childPids) {
            killPidTree(pid);
        }
        for (Process p : started) {
            p.waitFor(2, TimeUnit.SECONDS);
            assertThat(p.isAlive())
                    .as("测试子进程必须被清理：pid=%s", p.pid())
                    .isFalse();
        }
        for (Long pid : childPids) {
            assertThat(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false))
                    .as("测试孙进程必须被清理：pid=%s", pid)
                    .isFalse();
        }
        started.clear();
        childPids.clear();
    }

    private static void killTree(Process process) {
        List<ProcessHandle> descendants = process.descendants().toList();
        process.destroy();
        try {
            process.waitFor(2, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (process.isAlive()) {
            process.destroyForcibly();
        }
        descendants.forEach(ProcessHandle::destroyForcibly);
    }

    private static void killPidTree(long pid) {
        ProcessHandle.of(pid).ifPresent(handle -> {
            List<ProcessHandle> descendants = handle.descendants().toList();
            handle.destroy();
            try {
                Thread.sleep(200L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            if (handle.isAlive()) {
                handle.destroyForcibly();
            }
            descendants.forEach(ProcessHandle::destroyForcibly);
        });
    }

    private Process start(ProcessBuilder builder) throws IOException {
        // 子进程不得继承 surefire 的 stdout/stderr（会污染 forked JVM 通道），
        // 统一重定向到临时文件；DISCARD 在本机 Windows 下会让子进程起不来，实测弃用。
        Path childLog = Files.createTempFile("ocr-test-child-", ".log");
        childLog.toFile().deleteOnExit();
        builder.redirectErrorStream(true);
        builder.redirectOutput(ProcessBuilder.Redirect.to(childLog.toFile()));
        Process process = builder.start();
        started.add(process);
        return process;
    }

    private static String javaBin() {
        return ProcessHandle.current().info().command().orElse("java");
    }

    @Test
    void failsFastWhenOcrEnabledButEvictDisabled() {
        OcrProperties props = new OcrProperties();
        props.setEnabled(true);
        props.setEvictEmbedding(false);

        assertThatThrownBy(() -> new OcrStartupValidator(props).start())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("OCR 必须能驱逐 embedding")
                .hasMessageContaining("永远排不上显存");
    }

    @Test
    void failsWhenOcrPortAlreadyOccupied() throws Exception {
        try (ServerSocket occupied = new ServerSocket()) {
            occupied.bind(new InetSocketAddress("127.0.0.1", 0));
            OcrProperties props = new OcrProperties();
            props.setEnabled(true);
            props.setEvictEmbedding(true);
            props.setEndpoint("http://127.0.0.1:" + occupied.getLocalPort());

            assertThatThrownBy(() -> new OcrStartupValidator(props).start())
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("残留 OCR 侧车")
                    .hasMessageContaining(String.valueOf(occupied.getLocalPort()));
        }
    }

    @Test
    void doesNotProbePortWhenOcrDisabled() throws Exception {
        try (ServerSocket occupied = new ServerSocket()) {
            occupied.bind(new InetSocketAddress("127.0.0.1", 0));
            OcrProperties props = new OcrProperties();
            props.setEnabled(false);
            props.setEndpoint("http://127.0.0.1:" + occupied.getLocalPort());

            assertThatCode(() -> new OcrStartupValidator(props).start()).doesNotThrowAnyException();
        }
    }

    @Test
    void passesWithEvictEnabledAndFreePort() {
        OcrProperties props = new OcrProperties();
        props.setEnabled(true);
        props.setEvictEmbedding(true);
        props.setEndpoint("http://127.0.0.1:" + freePort());

        assertThatCode(() -> new OcrStartupValidator(props).start()).doesNotThrowAnyException();
    }

    @Test
    void doesNotKillNonOcrProcessWhenPidFileWasReused() throws Exception {
        int port = freePort();
        Process sleeper = startPortSleeper(port);
        long sleeperPid = sleeper.pid();
        OcrPidFile.write(port, sleeperPid, startOf(sleeper), new OcrProperties().getScriptPath());
        try {
            waitPortBound(port, 15_000L, sleeper);
            OcrProperties props = new OcrProperties();
            props.setEnabled(true);
            props.setEvictEmbedding(true);
            props.setEndpoint("http://127.0.0.1:" + port);

            org.assertj.core.api.Assertions.assertThatThrownBy(
                            () -> new OcrStartupValidator(props).start())
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("残留 OCR 侧车");

            org.assertj.core.api.Assertions.assertThat(sleeper.isAlive()).isTrue();
            org.assertj.core.api.Assertions.assertThat(sleeper.pid()).isEqualTo(sleeperPid);
        } finally {
            sleeper.destroyForcibly();
            OcrPidFile.delete(port);
        }
    }

    @Test
    void reclaimsOwnOrphanAndContinuesStartup() throws Exception {
        int port = freePort();
        Process orphan = startHealthSleeper(port);
        OcrPidFile.write(port, orphan.pid(), startOf(orphan), new OcrProperties().getScriptPath());
        try {
            waitHealth(port, 5000L);
            OcrProperties props = new OcrProperties();
            props.setEnabled(true);
            props.setEvictEmbedding(true);
            props.setEndpoint("http://127.0.0.1:" + port);

            new OcrStartupValidator(props).start();

            assertThat(orphan.waitFor(3, TimeUnit.SECONDS)).isTrue();
            assertThat(orphan.isAlive()).isFalse();
        } finally {
            OcrPidFile.delete(port);
        }
    }

    @Test
    void doesNotKillNonOwnProcessWhenPortOccupiedByJava() throws Exception {
        int port = freePort();
        Process nonOwn = startSleeper();
        Process portHolder = startPortSleeper(port);
        long nonOwnPid = nonOwn.pid();
        OcrPidFile.write(port, nonOwnPid, startOf(nonOwn), new OcrProperties().getScriptPath());
        try {
            waitPortBound(port, 15_000L, portHolder);
            assertThatThrownBy(() -> validator(port).start())
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("残留 OCR 侧车");
            assertThat(nonOwn.isAlive()).isTrue();
            assertThat(nonOwn.pid()).isEqualTo(nonOwnPid);
            assertThat(portHolder.isAlive()).isTrue();
        } finally {
            OcrPidFile.delete(port);
        }
    }

    @Test
    void foreignProcessHoldingPortWithMatchingPidFileIsNotKilled() throws Exception {
        int port = freePort();
        Process holder = startPortSleeper(port);
        long holderPid = holder.pid();
        OcrPidFile.write(port, holderPid, startOf(holder), new OcrProperties().getScriptPath());
        ch.qos.logback.classic.Logger logger =
                (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(
                        OcrStartupValidator.class);
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> appender =
                new ch.qos.logback.core.read.ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            waitPortBound(port, 15_000L, holder);
            assertThatThrownBy(() -> validator(port).start())
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("残留 OCR 侧车");
            assertThat(holder.isAlive()).isTrue();
            assertThat(holder.pid()).isEqualTo(holderPid);
            assertThat(appender.list).anySatisfy(e -> {
                assertThat(e.getLevel()).isEqualTo(ch.qos.logback.classic.Level.WARN);
                assertThat(e.getFormattedMessage()).contains("不回收");
            });
        } finally {
            logger.detachAppender(appender);
            OcrPidFile.delete(port);
        }
    }

    @Test
    void innocentProcessWithMismatchedStartInstantIsNotKilled() throws Exception {
        int port = freePort();
        Process nonOwn = startSleeper();
        Process portHolder = startPortSleeper(port);
        long nonOwnPid = nonOwn.pid();
        // 故意写错 startEpochMillis（1），命中“PID 复用/时间不匹配”保护
        OcrPidFile.write(port, nonOwnPid, 1L, new OcrProperties().getScriptPath());
        try {
            waitPortBound(port, 15_000L, portHolder);
            assertThatThrownBy(() -> validator(port).start())
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("残留 OCR 侧车");
            assertThat(nonOwn.isAlive()).isTrue();
            assertThat(nonOwn.pid()).isEqualTo(nonOwnPid);
            assertThat(portHolder.isAlive()).isTrue();
        } finally {
            OcrPidFile.delete(port);
        }
    }

    @Test
    void oldPidFileFormatIsNotTrustedAndNeverKills() throws Exception {
        int port = freePort();
        Process portHolder = startPortSleeper(port);
        long holderPid = portHolder.pid();
        try {
            waitPortBound(port, 15_000L, portHolder);
            Files.createDirectories(OcrPidFile.path(port).getParent());
            Files.writeString(OcrPidFile.path(port), String.valueOf(holderPid) + "\n");
            assertThatThrownBy(() -> validator(port).start())
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("残留 OCR 侧车");
            assertThat(portHolder.isAlive()).isTrue();
            assertThat(portHolder.pid()).isEqualTo(holderPid);
        } finally {
            portHolder.destroyForcibly();
            OcrPidFile.delete(port);
        }
    }

    @Test
    void lifecyclePhaseIsBeforeWebServerAndRunningStateIsHonest() throws Exception {
        OcrProperties props = new OcrProperties();
        props.setEnabled(false); // 关闭 OCR：不探测端口，但仍须有明确的运行态
        OcrStartupValidator validator = new OcrStartupValidator(props);

        assertThat(validator.getPhase()).isEqualTo(Integer.MAX_VALUE - 4096);
        // 关系断言（不硬编码方向）：DefaultLifecycleProcessor 升序启动 ⇒
        // phase 必须小于 Web 服务器的 phase，才会在 Tomcat bind 之前 start()。
        assertThat(validator.getPhase()).isLessThan(bootWebServerStartPhase());
        assertThat(validator.isAutoStartup()).isTrue();
        assertThat(validator.isRunning()).isFalse();

        validator.start();
        assertThat(validator.isRunning()).isTrue();

        validator.stop();
        assertThat(validator.isRunning()).isFalse();
    }

    /**
     * 取 Boot 4 真实 Web 服务器启动 phase。该类包级私有，只能反射构造（参数无副作用），
     * 不在测试里抄 {@code MAX_VALUE - 2048}：Boot 升级后常量若变，这里会跟着变。
     */
    private static int bootWebServerStartPhase() throws Exception {
        Class<?> lifecycleClass = Class.forName(
                "org.springframework.boot.web.server.servlet.context.WebServerStartStopLifecycle");
        var constructor = lifecycleClass.getDeclaredConstructor(
                Class.forName("org.springframework.boot.web.server.servlet.context."
                        + "ServletWebServerApplicationContext"),
                Class.forName("org.springframework.boot.web.server.WebServer"));
        constructor.setAccessible(true);
        Object lifecycle = constructor.newInstance(new Object[] {null, null});
        return ((SmartLifecycle) lifecycle).getPhase();
    }

    @Test
    void startFailureAbortsContextRefreshSoAppNeverBecomesServiceable() {
        OcrProperties props = new OcrProperties();
        props.setEnabled(true);
        props.setEvictEmbedding(false);

        try (AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext()) {
            ctx.registerBean(OcrProperties.class, () -> props);
            ctx.registerBean(OcrStartupValidator.class, () -> new OcrStartupValidator(props));

            assertThatThrownBy(ctx::refresh)
                    .isInstanceOf(ApplicationContextException.class)
                    .hasRootCauseInstanceOf(IllegalStateException.class)
                    .hasRootCauseMessage(OcrStartupValidator.EVICT_DISABLED_MESSAGE);
            // 上下文未激活 = 应用不进入可服务状态（fail-fast，不是 warn 后继续）
            assertThat(ctx.isActive()).isFalse();
        }
    }

    private static OcrStartupValidator validator(int port) {
        OcrProperties props = new OcrProperties();
        props.setEnabled(true);
        props.setEvictEmbedding(true);
        props.setEndpoint("http://127.0.0.1:" + port);
        return new OcrStartupValidator(props);
    }

    private Process startPortSleeper(int port) throws Exception {
        return start(new ProcessBuilder(javaBin(), "-cp", System.getProperty("java.class.path"),
                PortSleeper.class.getName(), String.valueOf(port)));
    }

    private Process startSleeper() throws Exception {
        return start(new ProcessBuilder(javaBin(), "-cp", System.getProperty("java.class.path"),
                Sleeper.class.getName()));
    }

    private Process startHealthSleeper(int port) throws Exception {
        return start(new ProcessBuilder(javaBin(), "-cp", System.getProperty("java.class.path"),
                HealthSleeper.class.getName(), String.valueOf(port)));
    }

    private static long startOf(Process process) {
        return process.toHandle().info().startInstant()
                .map(java.time.Instant::toEpochMilli).orElse(-1L);
    }

    @Test
    void ownScriptProcessThatDoesNotAnswerHealthIsNotKilled() throws Exception {
        int port = freePort();
        Process nonOwn = startSleeper();
        Process portHolder = startPortSleeper(port);
        long nonOwnPid = nonOwn.pid();
        Path script = Path.of("target", ".ocr", "serve_ocr-test-" + port + ".py").toAbsolutePath();
        OcrPidFile.write(port, nonOwnPid, startOf(nonOwn), script.toString());
        try {
            waitPortBound(port, 15_000L, portHolder);
            OcrProperties props = new OcrProperties();
            props.setEnabled(true);
            props.setEvictEmbedding(true);
            props.setEndpoint("http://127.0.0.1:" + port);
            props.setScriptPath(script.toString());
            assertThatThrownBy(() -> new OcrStartupValidator(props).start())
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("残留 OCR 侧车");
            assertThat(nonOwn.isAlive()).isTrue();
            assertThat(nonOwn.pid()).isEqualTo(nonOwnPid);
            assertThat(portHolder.isAlive()).isTrue();
        } finally {
            OcrPidFile.delete(port);
        }
    }

    @Test
    void reclaimKillsOrphanDescendantsHoldingPort() throws Exception {
        int port = freePort();
        Path marker = Files.createTempFile("orphan-parent-script-", ".txt");
        Path childPidFile = Files.createTempFile("orphan-child-", ".pid");
        Process parentProc = start(new ProcessBuilder(javaBin(), "-cp",
                System.getProperty("java.class.path"), OrphanParent.class.getName(),
                String.valueOf(port), childPidFile.toString()));
        long parentPid = parentProc.pid();
        OcrPidFile.write(port, parentPid, startOf(parentProc), marker.toString());
        long childPid = -1L;
        try {
            waitHealth(port, 5000L);
            childPid = Long.parseLong(Files.readString(childPidFile).trim());
            childPids.add(childPid);
            OcrProperties props = new OcrProperties();
            props.setEnabled(true);
            props.setEvictEmbedding(true);
            props.setEndpoint("http://127.0.0.1:" + port);
            props.setScriptPath(marker.toString());

            new OcrStartupValidator(props).start();

            assertThat(parentProc.waitFor(3, TimeUnit.SECONDS)).isTrue();
            waitDead(childPid, 3000L);
            assertThat(ProcessHandle.of(childPid).map(ProcessHandle::isAlive).orElse(false)).isFalse();
            assertThat(isPortBindable(port)).isTrue();
        } finally {
            OcrPidFile.delete(port);
            Files.deleteIfExists(childPidFile);
            Files.deleteIfExists(marker);
        }
    }

    private static void waitHealth(int port, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            try {
                java.net.http.HttpClient http = java.net.http.HttpClient.newHttpClient();
                java.net.http.HttpRequest req = java.net.http.HttpRequest.newBuilder(
                                java.net.URI.create("http://127.0.0.1:" + port + "/health"))
                        .timeout(java.time.Duration.ofMillis(500)).GET().build();
                if (http.send(req, java.net.http.HttpResponse.BodyHandlers.ofString())
                        .statusCode() == 200) {
                    return;
                }
            } catch (Exception ignored) {
            }
            Thread.sleep(50L);
        }
        throw new IllegalStateException("health not ready");
    }

    private static void waitDead(long pid, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false) == false) {
                return;
            }
            Thread.sleep(50L);
        }
    }

    private static boolean isPortBindable(int port) {
        try (ServerSocket probe = new ServerSocket()) {
            probe.setReuseAddress(false);
            probe.bind(new InetSocketAddress("127.0.0.1", port));
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private static void waitPortBound(int port, long timeoutMs, Process sleeper) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        long start = System.currentTimeMillis();
        while (System.currentTimeMillis() < deadline) {
            try (ServerSocket probe = new ServerSocket()) {
                probe.bind(new InetSocketAddress("127.0.0.1", port));
            } catch (Exception e) {
                return;
            }
            if (!sleeper.isAlive()) {
                throw new IllegalStateException("T1 诊断：apache/python 侧车进程（pid=" + sleeper.pid()
                        + "）在端口 " + port + " 尚未 bind 时就已退出（elapsed="
                        + (System.currentTimeMillis() - start) + "ms），不是慢机器假红；"
                        + "应排查侧车为何起不来。");
            }
            Thread.sleep(100L);
        }
        throw new IllegalStateException("T1 诊断：apache/python 侧车进程（pid=" + sleeper.pid()
                + "）未在 " + timeoutMs + "ms 内绑定端口 " + port + "——"
                + "进程仍存活但监听超时，可能是机器负载过高或侧车 "
                + "startup 阻塞；已等待超时，非固定 sleep 兜底。");
    }

    private static int freePort() {
        try (ServerSocket socket = new ServerSocket()) {
            socket.bind(new InetSocketAddress("127.0.0.1", 0));
            return socket.getLocalPort();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
