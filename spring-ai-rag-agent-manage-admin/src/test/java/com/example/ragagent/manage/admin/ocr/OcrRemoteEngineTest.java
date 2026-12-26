package com.example.ragagent.manage.admin.ocr;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import com.sun.net.httpserver.HttpServer;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 批 3-A：remote 引擎用 JDK 自带 {@link HttpServer} 起本地桩（不引新依赖、断网可跑），
 * 断言线路契约、鉴权头、超时与非 200 的可读失败。
 */
class OcrRemoteEngineTest {

    private HttpServer server;

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    private String start(com.sun.net.httpserver.HttpHandler handler) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/ocr", handler);
        server.start();
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private static OcrPageRequest request() {
        return new OcrPageRequest(7, "png-bytes".getBytes(StandardCharsets.UTF_8), "image/png", "zh");
    }

    @Test
    void postsContractAndParsesMarkdown() throws Exception {
        AtomicReference<String> body = new AtomicReference<>();
        AtomicReference<String> authorization = new AtomicReference<>();
        String endpoint = start(exchange -> {
            body.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            byte[] response = "{\"page_no\":7,\"markdown\":\"# 第 7 页\\n\\n识别结果\"}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(response);
            }
        });

        OcrProperties props = new OcrProperties();
        props.setEndpoint(endpoint);
        props.setApiKey("secret-key");
        OcrPageResult result = new OcrRemoteEngine(props, new ObjectMapper()).recognize(request());

        JsonNode sent = new ObjectMapper().readTree(body.get());
        assertThat(sent.path("page_no").asInt()).isEqualTo(7);
        assertThat(sent.path("image_base64").asText()).isEqualTo("cG5nLWJ5dGVz");
        assertThat(authorization.get()).isEqualTo("Bearer secret-key");
        assertThat(result.pageNo()).isEqualTo(7);
        assertThat(result.markdown()).contains("第 7 页", "识别结果");
        assertThat(result.elapsedMs()).isGreaterThanOrEqualTo(0L);
    }

    @Test
    void non200ThrowsReadableEngineException() throws Exception {
        String endpoint = start(exchange -> {
            byte[] response = "service down".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(503, response.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(response);
            }
        });
        OcrProperties props = new OcrProperties();
        props.setEndpoint(endpoint);

        assertThatThrownBy(() -> new OcrRemoteEngine(props, new ObjectMapper()).recognize(request()))
                .isInstanceOfSatisfying(OcrEngineException.class, e -> {
                    assertThat(e).hasMessageContaining("OCR remote HTTP 503")
                            .hasMessageContaining("service down");
                    assertThat(e.isRetryable()).isTrue();
                });
    }

    @Test
    void clientErrorIsNonRetryableBut429IsRetryable() throws Exception {
        OcrProperties props401 = new OcrProperties();
        props401.setEndpoint(start(exchange -> {
            byte[] response = "unauthorized".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(401, response.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(response);
            }
        }));
        assertThatThrownBy(() -> new OcrRemoteEngine(props401, new ObjectMapper()).recognize(request()))
                .isInstanceOfSatisfying(OcrEngineException.class,
                        e -> assertThat(e.isRetryable()).isFalse());

        tearDown();
        OcrProperties props429 = new OcrProperties();
        props429.setEndpoint(start(exchange -> {
            byte[] response = "rate limited".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(429, response.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(response);
            }
        }));
        assertThatThrownBy(() -> new OcrRemoteEngine(props429, new ObjectMapper()).recognize(request()))
                .isInstanceOfSatisfying(OcrEngineException.class,
                        e -> assertThat(e.isRetryable()).isTrue());
    }

    /**
     * A3：原「服务端睡 500ms」改为「服务端被 latch hold 住」——证明的是同一件事（客户端先超时），
     * 但耗时可压缩到 ~120ms，且用 {@code gate.getCount()==1} 反证「服务端确实还没应答」。
     */
    @Test
    @Timeout(15)
    void timeoutBecomesEngineException() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch gate = new CountDownLatch(1);
        String endpoint = start(exchange -> {
            entered.countDown();
            try {
                gate.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            byte[] response = "{}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, response.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(response);
            }
        });
        OcrProperties props = new OcrProperties();
        props.setEndpoint(endpoint);
        // 深审硬化：120ms 在冷 JVM/重载下可能在请求到达服务端前就超时 → handler 从未 countDown 而假红。
        // 500ms 仍是服务端 5s hold 的 1/10，证明强度不变。
        props.setPageTimeoutMs(500);
        OcrRemoteEngine engine = new OcrRemoteEngine(props, new ObjectMapper());

        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread call = new Thread(() -> {
            try {
                engine.recognize(request());
            } catch (Throwable t) {
                failure.set(t);
            }
        });
        long begin = System.nanoTime();
        call.start();
        try {
            assertThat(entered.await(3, TimeUnit.SECONDS)).as("服务端已进入并被 hold").isTrue();
            call.join(3000L);
            assertThat(call.isAlive()).as("客户端应在 500ms 后超时返回，不等服务端应答").isFalse();
            assertThat((System.nanoTime() - begin) / 1_000_000L)
                    .as("耗时应在客户端超时量级，不是服务端 5s").isLessThan(3000L);
            assertThat(failure.get()).isInstanceOf(OcrEngineException.class)
                    .hasMessageContaining("OCR remote 请求失败");
            assertThat(gate.getCount()).as("服务端还没应答 → 确实是客户端超时").isEqualTo(1L);
        } finally {
            gate.countDown();
        }
    }
}