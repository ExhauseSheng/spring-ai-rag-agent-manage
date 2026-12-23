package com.example.ragagent.manage.admin.ocr;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

/**
 * OCR 侧车 PID 归属文件（S44-17，schemaVersion=2）：启动器写自己的子进程 PID + 真实
 * startInstant + 端口 + scriptPath；启动校验据此区分“自家孤儿”和“别人的进程”。
 *
 * <p>路径固定 {@code <cwd>/target/.ocr/serve_ocr-<port>.pid}（target 已 gitignore）；
 * 旧格式（只有 pid）视为不可信，绝不据此 kill。人工清理：删文件或按日志 taskkill。</p>
 *
 * <p><b>为什么记 startInstant/scriptPath 而不是命令行</b>：Windows 上 JVM 读不到任何非
 * Java 进程的 {@code commandLine()/arguments()}（连自己刚 spawn 的子进程也是空），
 * 所以“命令行含 python”这类判据不可用。归属判定只看 pid 存活 + startInstant（治 PID
 * 复用）+ port + scriptPath，再加 {@code /health} 的功能身份校验。</p>
 */
public final class OcrPidFile {

    public static final int SCHEMA = 2;

    public record Entry(int schemaVersion, long pid, long startEpochMillis, int port,
                        String scriptPath) {
    }

    private OcrPidFile() {
    }

    public static Path path(int port) {
        return Path.of(System.getProperty("user.dir"), "target", ".ocr",
                "serve_ocr-" + port + ".pid");
    }

    /** 写 v2 格式；scriptPath 放最后（允许空格，字段间用 TAB）。 */
    public static boolean write(int port, long pid, long startEpochMillis, String scriptPath) {
        String safeScript = scriptPath == null ? "" : scriptPath.replace('\t', ' ').replace('\n', ' ');
        String line = SCHEMA + "\t" + pid + "\t" + startEpochMillis + "\t" + port + "\t" + safeScript;
        try {
            Path file = path(port);
            Files.createDirectories(file.getParent());
            Files.writeString(file, line + "\n", StandardCharsets.UTF_8);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    /** 只接受 schemaVersion=2；旧格式/损坏返回 empty（不可信）。 */
    public static Optional<Entry> read(int port) {
        try {
            Path p = path(port);
            if (!Files.exists(p)) {
                return Optional.empty();
            }
            String[] parts = Files.readString(p, StandardCharsets.UTF_8).trim().split("\t", 5);
            if (parts.length != 5) {
                return Optional.empty();
            }
            int schema = Integer.parseInt(parts[0].trim());
            if (schema != SCHEMA) {
                return Optional.empty();
            }
            return Optional.of(new Entry(schema,
                    Long.parseLong(parts[1].trim()),
                    Long.parseLong(parts[2].trim()),
                    Integer.parseInt(parts[3].trim()),
                    parts[4]));
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    public static void delete(int port) {
        try {
            Files.deleteIfExists(path(port));
        } catch (IOException ignored) {
        }
    }
}
