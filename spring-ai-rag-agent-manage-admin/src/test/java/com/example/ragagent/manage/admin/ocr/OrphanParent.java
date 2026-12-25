package com.example.ragagent.manage.admin.ocr;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 测试辅助：父进程拉起 HealthSleeper 子进程占端口并写子 PID，然后休眠。
 * 用 Java 父子进程替代临时 python 父子脚本，验证 validator 会回收整个进程树。
 */
public final class OrphanParent {
    public static void main(String[] args) throws Exception {
        int port = Integer.parseInt(args[0]);
        Path childPidFile = Path.of(args[1]);
        String javaBin = ProcessHandle.current().info().command().orElse("java");
        ProcessBuilder builder = new ProcessBuilder(javaBin, "-cp",
                System.getProperty("java.class.path"), HealthSleeper.class.getName(),
                String.valueOf(port));
        builder.redirectOutput(ProcessBuilder.Redirect.DISCARD);
        builder.redirectError(ProcessBuilder.Redirect.DISCARD);
        Process child = builder.start();
        Files.writeString(childPidFile, String.valueOf(child.pid()));
        Thread.sleep(30_000L);
    }
}