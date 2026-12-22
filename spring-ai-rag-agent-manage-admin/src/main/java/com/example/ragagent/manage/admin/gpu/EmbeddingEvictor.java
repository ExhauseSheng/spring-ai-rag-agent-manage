package com.example.ragagent.manage.admin.gpu;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import tools.jackson.databind.ObjectMapper;

/**
 * 驱逐驻留的 Ollama embedding（P1.2-S41）：{@code POST /api/embed} 携带 {@code keep_alive:0}。
 *
 * <p>Ollama 没有独立 unload 端点；embedding-only 模型也不支持 {@code /api/generate}，
 * 因此用一次极小的 embed（input="warm"）把模型当前次请求后立即卸载。</p>
 *
 * <p><b>默认不启用</b>：在线问答每题都要 embedding，驱逐会让所有请求冷启；
 * 仅 {@code app.gpu.evict-embedding-on-pressure=true}（离线批处理窗口）才允许调用。</p>
 */
@Component
public class EmbeddingEvictor {

    private static final Logger log = LoggerFactory.getLogger(EmbeddingEvictor.class);

    private final HttpClient http;
    private final ObjectMapper mapper;
    private final String endpoint;
    private final String model;

    public EmbeddingEvictor(@Value("${spring.ai.ollama.base-url:http://127.0.0.1:11434}") String endpoint,
                            @Value("${spring.ai.ollama.embedding.model:qwen3-embedding:0.6b}") String model,
                            ObjectMapper mapper) {
        this.endpoint = endpoint;
        this.model = model;
        this.mapper = mapper;
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(500))
                .build();
    }

    /** 返回是否成功发出卸载请求；任何失败只 WARN，不抛到调用方。 */
    public boolean unloadEmbedding() {
        try {
            Map<String, Object> payload = new HashMap<>();
            payload.put("model", model);
            payload.put("input", "warm");
            payload.put("keep_alive", 0);
            HttpRequest request = HttpRequest.newBuilder(URI.create(endpoint + "/api/embed"))
                    .timeout(Duration.ofSeconds(3))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(payload)))
                    .build();
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 200) {
                log.info("已驱逐 embedding（keep_alive=0）model={}", model);
                return true;
            }
            log.warn("驱逐 embedding 失败：Ollama HTTP {} model={}", response.statusCode(), model);
            return false;
        } catch (Exception e) {
            log.warn("驱逐 embedding 失败：{} model={}", e.getMessage(), model);
            return false;
        }
    }
}