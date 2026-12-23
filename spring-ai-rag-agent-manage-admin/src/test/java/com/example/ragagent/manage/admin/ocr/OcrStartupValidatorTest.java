package com.example.ragagent.manage.admin.ocr;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/**
 * P1.2-S39 启动前置校验：evict=false fail fast；8020 残留只在 OCR 开启时拦截。
 */
class OcrStartupValidatorTest {

    @Test
    void failsFastWhenOcrEnabledButEvictDisabled() {
        OcrProperties props = new OcrProperties();
        props.setEnabled(true);
        props.setEvictEmbedding(false);

        assertThatThrownBy(() -> new OcrStartupValidator(props).run(null))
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

            assertThatThrownBy(() -> new OcrStartupValidator(props).run(null))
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

            assertThatCode(() -> new OcrStartupValidator(props).run(null)).doesNotThrowAnyException();
        }
    }

    @Test
    void passesWithEvictEnabledAndFreePort() {
        OcrProperties props = new OcrProperties();
        props.setEnabled(true);
        props.setEvictEmbedding(true);
        props.setEndpoint("http://127.0.0.1:" + freePort());

        assertThatCode(() -> new OcrStartupValidator(props).run(null)).doesNotThrowAnyException();
    }

    @Test
    void doesNotKillNonOcrProcessWhenPidFileWasReused() throws Exception {
        int port = freePort();
        String javaBin = ProcessHandle.current().info().command().orElse("java");
        Process sleeper = new ProcessBuilder(javaBin, "-cp",
                System.getProperty("java.class.path"), PortSleeper.class.getName(),
                String.valueOf(port)).start();
        long sleeperPid = sleeper.pid();
        OcrPidFile.write(port, sleeperPid, startOf(sleeper), new OcrProperties().getScriptPath());
        try {
            waitPortBound(port, 5000L);
            OcrProperties props = new OcrProperties();
            props.setEnabled(true);
            props.setEvictEmbedding(true);
            props.setEndpoint("http://127.0.0.1:" + port);

            org.assertj.core.api.Assertions.assertThatThrownBy(
                            () -> new OcrStartupValidator(props).run(null))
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
        Assumptions.assumeTrue(pythonAvailable(), "python unavailable");
        int port = freePort();
        Path dir = Files.createTempDirectory("ocr-orphan");
        Path script = dir.resolve("serve_ocr.py");
        Files.writeString(script, """
                import json, sys
                from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
                port = int(sys.argv[2])
                class H(BaseHTTPRequestHandler):
                    def do_GET(self):
                        body = json.dumps({"status": "ok", "device": "cuda",
                                           "cuda_available": True, "model_loaded": False}).encode()
                        self.send_response(200)
                        self.send_header("Content-Length", str(len(body)))
                        self.end_headers(); self.wfile.write(body)
                    def log_message(self, *a): pass
                ThreadingHTTPServer(("127.0.0.1", port), H).serve_forever()
                """);
        Process orphan = new ProcessBuilder("python", script.toString(), "--port", String.valueOf(port)).start();
        OcrPidFile.write(port, orphan.pid(), startOf(orphan), new OcrProperties().getScriptPath());
        try {
            waitPortBound(port, 5000L);
            OcrProperties props = new OcrProperties();
            props.setEnabled(true);
            props.setEvictEmbedding(true);
            props.setEndpoint("http://127.0.0.1:" + port);

            new OcrStartupValidator(props).run(null);

            org.assertj.core.api.Assertions.assertThat(orphan.waitFor(3, TimeUnit.SECONDS)).isTrue();
        } finally {
            if (orphan.isAlive()) {
                orphan.destroyForcibly();
            }
            OcrPidFile.delete(port);
            Files.deleteIfExists(script);
            Files.deleteIfExists(dir);
        }
    }

    @Test
    void doesNotKillNonOwnPythonWhenPortOccupiedByJava() throws Exception {
        Assumptions.assumeTrue(pythonAvailable(), "python unavailable");
        int port = freePort();
        Process python = new ProcessBuilder("python", "-c", "import time; time.sleep(30)").start();
        Process portHolder = startPortSleeper(port);
        long pyPid = python.pid();
        OcrPidFile.write(port, pyPid, startOf(python), new OcrProperties().getScriptPath());
        try {
            waitPortBound(port, 5000L);
            assertThatThrownBy(() -> validator(port).run(null))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("残留 OCR 侧车");
            assertThat(python.isAlive()).isTrue();
            assertThat(python.pid()).isEqualTo(pyPid);
            assertThat(portHolder.isAlive()).isTrue();
        } finally {
            python.destroyForcibly();
            portHolder.destroyForcibly();
            OcrPidFile.delete(port);
        }
    }

    @Test
    void foreignPythonHoldingPortWithMatchingPidFileIsNotKilled() throws Exception {
        Assumptions.assumeTrue(pythonAvailable(), "python unavailable");
        int port = freePort();
        String code = "import socket,time; s=socket.socket(); s.bind(('127.0.0.1'," + port
                + ")); s.listen(1); time.sleep(30)";
        Process python = new ProcessBuilder("python", "-c", code).start();
        long pyPid = python.pid();
        OcrPidFile.write(port, pyPid, startOf(python), new OcrProperties().getScriptPath());
        ch.qos.logback.classic.Logger logger =
                (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(
                        OcrStartupValidator.class);
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> appender =
                new ch.qos.logback.core.read.ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            waitPortBound(port, 5000L);
            assertThatThrownBy(() -> validator(port).run(null))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("残留 OCR 侧车");
            assertThat(python.isAlive()).isTrue();
            assertThat(python.pid()).isEqualTo(pyPid);
            assertThat(appender.list).anySatisfy(e -> {
                assertThat(e.getLevel()).isEqualTo(ch.qos.logback.classic.Level.WARN);
                assertThat(e.getFormattedMessage()).contains("不回收");
            });
        } finally {
            logger.detachAppender(appender);
            python.destroyForcibly();
            OcrPidFile.delete(port);
        }
    }

    @Test
    void innocentPythonWithMismatchedStartInstantIsNotKilled() throws Exception {
        Assumptions.assumeTrue(pythonAvailable(), "python unavailable");
        int port = freePort();
        Process python = new ProcessBuilder("python", "-c", "import time; time.sleep(30)").start();
        Process portHolder = startPortSleeper(port);
        long pyPid = python.pid();
        // 故意写错 startEpochMillis（1），命中“PID 复用/时间不匹配”保护
        OcrPidFile.write(port, pyPid, 1L, new OcrProperties().getScriptPath());
        try {
            waitPortBound(port, 5000L);
            assertThatThrownBy(() -> validator(port).run(null))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("残留 OCR 侧车");
            assertThat(python.isAlive()).isTrue();
            assertThat(python.pid()).isEqualTo(pyPid);
        } finally {
            python.destroyForcibly();
            portHolder.destroyForcibly();
            OcrPidFile.delete(port);
        }
    }

    @Test
    void oldPidFileFormatIsNotTrustedAndNeverKills() throws Exception {
        int port = freePort();
        Process portHolder = startPortSleeper(port);
        long holderPid = portHolder.pid();
        try {
            waitPortBound(port, 5000L);
            Files.createDirectories(OcrPidFile.path(port).getParent());
            Files.writeString(OcrPidFile.path(port), String.valueOf(holderPid) + "\n");
            assertThatThrownBy(() -> validator(port).run(null))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("残留 OCR 侧车");
            assertThat(portHolder.isAlive()).isTrue();
            assertThat(portHolder.pid()).isEqualTo(holderPid);
        } finally {
            portHolder.destroyForcibly();
            OcrPidFile.delete(port);
        }
    }

    private static OcrStartupValidator validator(int port) {
        OcrProperties props = new OcrProperties();
        props.setEnabled(true);
        props.setEvictEmbedding(true);
        props.setEndpoint("http://127.0.0.1:" + port);
        return new OcrStartupValidator(props);
    }

    private static Process startPortSleeper(int port) throws Exception {
        String javaBin = ProcessHandle.current().info().command().orElse("java");
        return new ProcessBuilder(javaBin, "-cp", System.getProperty("java.class.path"),
                PortSleeper.class.getName(), String.valueOf(port)).start();
    }

    private static long startOf(Process process) {
        return process.toHandle().info().startInstant()
                .map(java.time.Instant::toEpochMilli).orElse(-1L);
    }

    @Test
    void ownScriptProcessThatDoesNotAnswerHealthIsNotKilled() throws Exception {
        Assumptions.assumeTrue(pythonAvailable(), "python unavailable");
        int port = freePort();
        Process python = new ProcessBuilder("python", "-c", "import time; time.sleep(30)").start();
        Process portHolder = startPortSleeper(port);
        long pyPid = python.pid();
        Path script = Path.of("target", ".ocr", "serve_ocr-test-" + port + ".py").toAbsolutePath();
        OcrPidFile.write(port, pyPid, startOf(python), script.toString());
        try {
            waitPortBound(port, 5000L);
            OcrProperties props = new OcrProperties();
            props.setEnabled(true);
            props.setEvictEmbedding(true);
            props.setEndpoint("http://127.0.0.1:" + port);
            props.setScriptPath(script.toString());
            assertThatThrownBy(() -> new OcrStartupValidator(props).run(null))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("残留 OCR 侧车");
            assertThat(python.isAlive()).isTrue();
            assertThat(python.pid()).isEqualTo(pyPid);
        } finally {
            python.destroyForcibly();
            portHolder.destroyForcibly();
            OcrPidFile.delete(port);
        }
    }

    @Test
    void reclaimKillsOrphanDescendantsHoldingPort() throws Exception {
        Assumptions.assumeTrue(pythonAvailable(), "python unavailable");
        int port = freePort();
        Path dir = Files.createTempDirectory("ocr-parent");
        Path child = dir.resolve("child_ocr.py");
        Path parent = dir.resolve("serve_ocr.py");
        Path childPidFile = dir.resolve("child.pid");
        Files.writeString(child, """
                import json, sys
                from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
                port = int(sys.argv[1])
                class H(BaseHTTPRequestHandler):
                    def do_GET(self):
                        body = json.dumps({"status": "ok", "device": "cuda",
                                           "cuda_available": True, "model_loaded": False}).encode()
                        self.send_response(200)
                        self.send_header("Content-Length", str(len(body)))
                        self.end_headers(); self.wfile.write(body)
                    def log_message(self, *a): pass
                ThreadingHTTPServer(("127.0.0.1", port), H).serve_forever()
                """);
        Files.writeString(parent, """
                import subprocess, sys, time
                p = subprocess.Popen([sys.executable, sys.argv[2], sys.argv[1]])
                open(sys.argv[3], "w").write(str(p.pid))
                time.sleep(30)
                """);
        Process parentProc = new ProcessBuilder("python", parent.toString(),
                String.valueOf(port), child.toString(), childPidFile.toString()).start();
        long parentPid = parentProc.pid();
        OcrPidFile.write(port, parentPid, startOf(parentProc), parent.toString());
        try {
            waitHealth(port, 5000L);
            long childPid = Long.parseLong(Files.readString(childPidFile).trim());
            OcrProperties props = new OcrProperties();
            props.setEnabled(true);
            props.setEvictEmbedding(true);
            props.setEndpoint("http://127.0.0.1:" + port);
            props.setScriptPath(parent.toString());

            new OcrStartupValidator(props).run(null);

            assertThat(parentProc.waitFor(3, TimeUnit.SECONDS)).isTrue();
            waitDead(childPid, 3000L);
            assertThat(ProcessHandle.of(childPid).map(ProcessHandle::isAlive).orElse(false)).isFalse();
            assertThat(isPortBindable(port)).isTrue();
        } finally {
            if (parentProc.isAlive()) {
                parentProc.destroyForcibly();
            }
            OcrPidFile.delete(port);
            Files.deleteIfExists(child);
            Files.deleteIfExists(parent);
            Files.deleteIfExists(childPidFile);
            Files.deleteIfExists(dir);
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

    private static boolean pythonAvailable() {
        try {
            Process p = new ProcessBuilder("python", "--version").redirectErrorStream(true).start();
            return p.waitFor(5, TimeUnit.SECONDS) && p.exitValue() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    private static void waitPortBound(int port, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            try (ServerSocket probe = new ServerSocket()) {
                probe.bind(new InetSocketAddress("127.0.0.1", port));
            } catch (Exception e) {
                return;
            }
            Thread.sleep(50L);
        }
        throw new IllegalStateException("orphan did not bind port");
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