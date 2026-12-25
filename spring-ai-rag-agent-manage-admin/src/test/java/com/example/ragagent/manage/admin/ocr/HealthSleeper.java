package com.example.ragagent.manage.admin.ocr;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

import com.sun.net.httpserver.HttpServer;

/**
 * 测试辅助：占端口并返回 OCR /health 四键（status/device/cuda_available/model_loaded）。
 * 用 Java 子进程替代临时目录里的 python serve_ocr.py，避免 python 孤儿残留。
 */
public final class HealthSleeper {
    public static void main(String[] args) throws Exception {
        int port = Integer.parseInt(args[0]);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        byte[] body = ("{\"status\":\"loading\",\"process_up\":true,\"device\":\"unknown\","
                + "\"device_verified\":\"unknown\",\"device_claimed\":\"cuda\","
                + "\"cuda_available\":false,\"model_loaded\":false}")
                .getBytes(StandardCharsets.UTF_8);
        server.createContext("/health", exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        server.start();
        Thread.sleep(30_000L);
    }
}