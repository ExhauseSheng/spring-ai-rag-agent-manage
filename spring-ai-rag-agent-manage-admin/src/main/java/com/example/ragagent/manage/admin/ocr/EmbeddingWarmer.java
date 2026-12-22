package com.example.ragagent.manage.admin.ocr;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import tools.jackson.databind.ObjectMapper;

/**
 * OCR 租约释放后重新预热 Ollama embedding（S39）。
 *
 * <p>只在 worker 线程调用；失败最多重试 2 次（1s/3s），仍失败只 WARN 并跳过，
 * 下一次在线请求由 Ollama 自然冷启（绝不无限重试）。</p>
 */
@Component
public class EmbeddingWarmer {

    private static final Logger log = LoggerFactory.getLogger(EmbeddingWarmer.class);

    private final HttpClient http;
    private final ObjectMapper mapper;
    private final String endpoint;
    private final String model;

    public EmbeddingWarmer(@Value("${spring.ai.ollama.base-url:http://127.0.0.1:11434}") String endpoint,
                           @Value("${spring.ai.ollama.embedding.model:qwen3-embedding:0.6b}") String model,
                           ObjectMapper mapper) {
        this.endpoint = endpoint;
        this.model = model;
        this.mapper = mapper;
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(500))
                .build();
    }

    public boolean warm() {
        for (int attempt = 1; attempt <= 3; attempt++) {
            try {
                String body = mapper.writeValueAsString(Map.of(
                        "model", model, "input", "warm", "keep_alive", "5m"));
                HttpRequest request = HttpRequest.newBuilder(URI.create(endpoint + "/api/embed"))
                        .timeout(Duration.ofMillis(5000))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(body))
                        .build();
                HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() == 200) {
                    return true;
                }
                log.warn("embedding 重暖失败（{}/3）HTTP {} model={}",
                        attempt, response.statusCode(), model);
            } catch (Exception e) {
                log.warn("embedding 重暖失败（{}/3）{} model={}", attempt, e.getMessage(), model);
            }
            sleep(attempt == 1 ? 1000L : 3000L);
        }
        log.warn("embedding 重暖连续 3 次失败，跳过；下一次在线请求自然冷启 model={}", model);
        return false;
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}