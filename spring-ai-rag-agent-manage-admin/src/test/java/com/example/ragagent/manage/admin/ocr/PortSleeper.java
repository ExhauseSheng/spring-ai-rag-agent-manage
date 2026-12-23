package com.example.ragagent.manage.admin.ocr;

import java.net.InetSocketAddress;
import java.net.ServerSocket;

/** 测试辅助：非 python 进程占住端口，验证孤儿回收不会误杀。 */
public final class PortSleeper {
    public static void main(String[] args) throws Exception {
        try (ServerSocket socket = new ServerSocket()) {
            socket.bind(new InetSocketAddress("127.0.0.1", Integer.parseInt(args[0])));
            Thread.sleep(30_000L);
        }
    }
}
