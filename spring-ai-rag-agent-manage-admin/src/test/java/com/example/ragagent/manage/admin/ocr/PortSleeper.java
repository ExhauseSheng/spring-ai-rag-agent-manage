package com.example.ragagent.manage.admin.ocr;

import java.net.InetSocketAddress;
import java.net.ServerSocket;

/** 测试辅助：非 python 进程占住端口，验证孤儿回收不会误杀。 */
public final class PortSleeper {
    public static void main(String[] args) throws Exception {
        try (ServerSocket socket = new ServerSocket()) {
            socket.bind(new InetSocketAddress("127.0.0.1", Integer.parseInt(args[0])));
            // T2: no longer blind-sleep 30s holding target+port; exit promptly when parent (test JVM) dies,
            // covering the 'test crashed before @AfterEach killAll' path so helper procs can't squat on target.
            long parentPid = ProcessHandle.current().parent().map(ProcessHandle::pid).orElse(-1L);
            long deadline = System.currentTimeMillis() + 30_000L;
            while (System.currentTimeMillis() < deadline
                    && ProcessHandle.of(parentPid).map(ProcessHandle::isAlive).orElse(false)) {
                Thread.sleep(100L);
            }
        }
    }
}
