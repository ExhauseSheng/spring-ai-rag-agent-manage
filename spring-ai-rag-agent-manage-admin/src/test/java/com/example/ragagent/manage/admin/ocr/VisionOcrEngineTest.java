package com.example.ragagent.manage.admin.ocr;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import com.sun.net.httpserver.HttpServer;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 3-C：视觉引擎线路契约（JDK HttpServer 桩，零云端调用、零新依赖）。
 *
 * <p>断言：OpenAI 兼容 body 的 model/temperature/max_tokens、extra-body 的 thinking=disabled、
 * system 逐字转录提示、base64 图；以及 401 恰好一次、空 content 抛异常。</p>
 */
class VisionOcrEngineTest {

    private HttpServer server;

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    private String start(com.sun.net.httpserver.HttpHandler handler) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", handler);
        server.start();
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private static void json(com.sun.net.httpserver.HttpExchange exchange, int status, String body)
            throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private static OcrProperties props(String baseUrl) {
        OcrProperties props = new OcrProperties();
        props.getVision().setBaseUrl(baseUrl);
        props.getVision().setModel("test-vl");
        props.getVision().setApiKey("test-key");
        props.getVision().setTemperature(0.0);
        props.getVision().setMaxTokens(4096);
        props.getVision().setExtraBody(Map.of("thinking", Map.of("type", "disabled")));
        return props;
    }

    private static OcrPageRequest request() {
        return new OcrPageRequest(1, "png-bytes".getBytes(StandardCharsets.UTF_8), "image/png", null);
    }

    @Test
    void sendsOpenAiCompatibleBodyWithThinkingDisabledAndStrictPrompt() throws Exception {
        AtomicReference<String> body = new AtomicReference<>();
        AtomicReference<String> authorization = new AtomicReference<>();
        String base = start(exchange -> {
            body.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            json(exchange, 200,
                    "{\"choices\":[{\"message\":{\"content\":\"逐字转录结果\"}}]}");
        });

        OcrPageResult result = new VisionOcrEngine(props(base), new ObjectMapper()).recognize(request());

        JsonNode sent = new ObjectMapper().readTree(body.get());
        assertThat(sent.path("model").asText()).isEqualTo("test-vl");
        assertThat(sent.path("temperature").asDouble()).isEqualTo(0.0);
        assertThat(sent.path("max_tokens").asInt()).isEqualTo(4096);
        assertThat(sent.path("thinking").path("type").asText())
                .as("extra-body 全量透传：thinking.type=disabled")
                .isEqualTo("disabled");
        assertThat(sent.path("messages").get(0).path("role").asText()).isEqualTo("system");
        assertThat(sent.path("messages").get(0).path("content").asText()).contains("逐字转录");
        String imageUrl = sent.path("messages").get(1).path("content").get(1)
                .path("image_url").path("url").asText();
        assertThat(imageUrl).startsWith("data:image/png;base64,");
        assertThat(authorization.get()).isEqualTo("Bearer test-key");
        assertThat(result.markdown()).isEqualTo("逐字转录结果");
        assertThat(result.pageNo()).isEqualTo(1);
    }

    @Test
    void unauthorizedFailsFastAfterExactlyOneRequest() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        String base = start(exchange -> {
            calls.incrementAndGet();
            json(exchange, 401, "{\"error\":\"unauthorized\"}");
        });

        assertThatThrownBy(() -> new VisionOcrEngine(props(base), new ObjectMapper()).recognize(request()))
                .isInstanceOfSatisfying(OcrEngineException.class, e -> {
                    assertThat(e).hasMessageContaining("OCR vision HTTP 401");
                    assertThat(e.isRetryable()).isFalse();
                });
        assertThat(calls.get()).as("401 不重试：恰好一次请求").isEqualTo(1);
    }

    @Test
    void rateLimitAndServerErrorAreRetryable() throws Exception {
        String base429 = start(exchange -> json(exchange, 429, "{\"error\":\"limited\"}"));
        assertThatThrownBy(() -> new VisionOcrEngine(props(base429), new ObjectMapper()).recognize(request()))
                .isInstanceOfSatisfying(OcrEngineException.class,
                        e -> assertThat(e.isRetryable()).isTrue());

        tearDown();
        String base500 = start(exchange -> json(exchange, 500, "{\"error\":\"boom\"}"));
        assertThatThrownBy(() -> new VisionOcrEngine(props(base500), new ObjectMapper()).recognize(request()))
                .isInstanceOfSatisfying(OcrEngineException.class,
                        e -> assertThat(e.isRetryable()).isTrue());
    }

    @Test
    void emptyContentThrowsInsteadOfReturningBlankPage() throws Exception {
        String base = start(exchange -> json(exchange, 200,
                "{\"choices\":[{\"message\":{\"content\":\"\"}}]}"));

        assertThatThrownBy(() -> new VisionOcrEngine(props(base), new ObjectMapper()).recognize(request()))
                .isInstanceOf(OcrEngineException.class)
                .hasMessageContaining("空 content");
    }
}