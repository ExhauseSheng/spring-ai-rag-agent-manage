package com.example.ragagent.manage.admin.ocr;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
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
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/**
 * P5：侧车父进程看门狗（真实进程）。
 *
 * <p>launcher 契约 `--parent-pid` + env `OCR_PARENT_PID`。本测试用 Java Sleeper 当父桩，
 * Python harness 当 stub/child；覆盖：杀父 → ≤3s 自杀+端口释放；父活不自杀；
 * stub 死 → child 退；java 死 → stub+child 两代都退；正常 shutdown 干净。</p>
 */
class OcrParentWatchdogTest {

    private static final long EXIT_WAIT_MS = 3500L;

    private final List<Process> started = new ArrayList<>();
    private final List<Long> childPids = new ArrayList<>();

    @AfterEach
    void killAll() throws Exception {
        for (Process p : started) {
            killTree(p);
        }
        for (Long pid : childPids) {
            killPid(pid);
        }
        for (Process p : started) {
            p.waitFor(2, TimeUnit.SECONDS);
            assertThat(p.isAlive()).as("测试进程残留 pid=%s", p.pid()).isFalse();
        }
        for (Long pid : childPids) {
            assertThat(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false))
                    .as("测试孙进程残留 pid=%s", pid).isFalse();
        }
        started.clear();
        childPids.clear();
    }

    @Test
    void killsSidecarWithin3sWhenJavaParentDies() throws Exception {
        Assumptions.assumeTrue(pythonAvailable(), "python unavailable");
        int port = freePort();
        Process parent = startJavaSleeper();
        Process sidecar = startHarness("child", port, parent.pid(), null);
        waitHealth(port, 5000L);
        assertThat(sidecar.isAlive()).isTrue();

        parent.destroyForcibly();
        waitDead(sidecar.pid(), EXIT_WAIT_MS);
        assertThat(sidecar.isAlive()).isFalse();
        assertThat(waitPortFree(port, 3000L)).isTrue();
    }

    @Test
    void sidecarStaysAliveWhileParentAlive() throws Exception {
        Assumptions.assumeTrue(pythonAvailable(), "python unavailable");
        int port = freePort();
        Process parent = startJavaSleeper();
        Process sidecar = startHarness("child", port, parent.pid(), null);
        waitHealth(port, 5000L);

        Thread.sleep(1800L);
        assertThat(sidecar.isAlive()).as("父活着时侧车不许自杀").isTrue();
        assertThat(isPortBindable(port)).as("端口仍被侧车占用").isFalse();
    }

    @Test
    void childDiesWhenStubDies() throws Exception {
        Assumptions.assumeTrue(pythonAvailable(), "python unavailable");
        int port = freePort();
        Process javaParent = startJavaSleeper();
        Path childPidFile = Files.createTempFile("watchdog-child-", ".pid");
        Process stub = startHarness("stub", port, javaParent.pid(), childPidFile.toString());
        waitHealth(port, 8000L);
        long childPid = Long.parseLong(Files.readString(childPidFile).trim());
        childPids.add(childPid);
        assertThat(ProcessHandle.of(childPid).map(ProcessHandle::isAlive).orElse(false)).isTrue();

        stub.destroyForcibly();
        waitDead(stub.pid(), EXIT_WAIT_MS);
        waitDead(childPid, EXIT_WAIT_MS);
        assertThat(ProcessHandle.of(childPid).map(ProcessHandle::isAlive).orElse(false)).isFalse();
        assertThat(waitPortFree(port, 3000L)).isTrue();
    }

    @Test
    void bothGenerationsDieWhenJavaParentDies() throws Exception {
        Assumptions.assumeTrue(pythonAvailable(), "python unavailable");
        int port = freePort();
        Process javaParent = startJavaSleeper();
        Path childPidFile = Files.createTempFile("watchdog-chain-", ".pid");
        Process stub = startHarness("stub", port, javaParent.pid(), childPidFile.toString());
        waitHealth(port, 8000L);
        long childPid = Long.parseLong(Files.readString(childPidFile).trim());
        childPids.add(childPid);

        javaParent.destroyForcibly();
        waitDead(stub.pid(), EXIT_WAIT_MS);
        waitDead(childPid, EXIT_WAIT_MS);
        assertThat(stub.isAlive()).isFalse();
        assertThat(ProcessHandle.of(childPid).map(ProcessHandle::isAlive).orElse(false)).isFalse();
        assertThat(waitPortFree(port, 3000L)).isTrue();
    }

    @Test
    void normalShutdownKillsSidecarAndReleasesPort() throws Exception {
        Assumptions.assumeTrue(pythonAvailable(), "python unavailable");
        int port = freePort();
        Process parent = startJavaSleeper();
        Process sidecar = startHarness("child", port, parent.pid(), null);
        waitHealth(port, 5000L);

        sidecar.destroyForcibly();
        waitDead(sidecar.pid(), 1500L);
        assertThat(sidecar.isAlive()).isFalse();
        assertThat(waitPortFree(port, 3000L)).isTrue();
    }

    // ----- helpers ----------------------------------------------------------

    private Process startJavaSleeper() throws Exception {
        return start(new ProcessBuilder(ProcessHandle.current().info().command().orElse("java"),
                "-cp", System.getProperty("java.class.path"), Sleeper.class.getName()));
    }

    private Process startHarness(String role, int port, long parentPid, String childPidFile)
            throws Exception {
        Path harness = harnessPath();
        List<String> cmd = new ArrayList<>(List.of("python", harness.toString(), role,
                "--port", String.valueOf(port), "--parent-pid", String.valueOf(parentPid)));
        if (childPidFile != null) {
            cmd.add("--child-pid-file");
            cmd.add(childPidFile);
        }
        return start(new ProcessBuilder(cmd));
    }

    private static Path harnessPath() {
        Path cwd = Paths.get(System.getProperty("user.dir"));
        if (Files.isRegularFile(cwd.resolve("tools/ocr/parent_watchdog_harness.py"))) {
            return cwd.resolve("tools/ocr/parent_watchdog_harness.py");
        }
        return cwd.getParent().resolve("tools/ocr/parent_watchdog_harness.py");
    }

    private Process start(ProcessBuilder builder) throws IOException {
        Path log = Files.createTempFile("watchdog-test-", ".log");
        log.toFile().deleteOnExit();
        builder.redirectErrorStream(true);
        builder.redirectOutput(ProcessBuilder.Redirect.to(log.toFile()));
        Process process = builder.start();
        started.add(process);
        return process;
    }

    private static boolean pythonAvailable() {
        try {
            Path log = Files.createTempFile("python-version-", ".log");
            log.toFile().deleteOnExit();
            ProcessBuilder pb = new ProcessBuilder("python", "--version");
            pb.redirectErrorStream(true);
            pb.redirectOutput(ProcessBuilder.Redirect.to(log.toFile()));
            Process p = pb.start();
            return p.waitFor(5, TimeUnit.SECONDS) && p.exitValue() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    private static void waitHealth(int port, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            try {
                HttpClient http = HttpClient.newBuilder()
                        .connectTimeout(Duration.ofMillis(400)).build();
                HttpRequest req = HttpRequest.newBuilder(
                                URI.create("http://127.0.0.1:" + port + "/health"))
                        .timeout(Duration.ofMillis(500)).GET().build();
                if (http.send(req, HttpResponse.BodyHandlers.ofString()).statusCode() == 200) {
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
            if (!ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false)) {
                return;
            }
            Thread.sleep(50L);
        }
    }

    private static boolean waitPortFree(int port, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (isPortBindable(port)) {
                return true;
            }
            Thread.sleep(50L);
        }
        return isPortBindable(port);
    }

    private static boolean isPortBindable(int port) {
        try (ServerSocket probe = new ServerSocket()) {
            // 侧车被强杀后可能有 TIME_WAIT；这里验证“无 listener”，不是验证端口从未使用
            probe.setReuseAddress(true);
            probe.bind(new InetSocketAddress("127.0.0.1", port));
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private static int freePort() {
        try (ServerSocket socket = new ServerSocket()) {
            socket.bind(new InetSocketAddress("127.0.0.1", 0));
            return socket.getLocalPort();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static void killTree(Process process) {
        List<ProcessHandle> descendants = process.descendants().toList();
        process.destroyForcibly();
        descendants.forEach(ProcessHandle::destroyForcibly);
    }

    private static void killPid(long pid) {
        ProcessHandle.of(pid).ifPresent(h -> {
            List<ProcessHandle> descendants = h.descendants().toList();
            h.destroyForcibly();
            descendants.forEach(ProcessHandle::destroyForcibly);
        });
    }
}