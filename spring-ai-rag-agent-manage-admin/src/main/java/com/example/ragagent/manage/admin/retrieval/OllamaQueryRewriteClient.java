package com.example.ragagent.manage.admin.retrieval;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;

import org.springframework.stereotype.Component;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * {@link QueryRewriteClient} 的本地 Ollama 实现（G3）：POST {endpoint}/api/generate，
 * stream=false、num_predict=64、keep_alive=5m（小模型常驻但不加载 qwen3:8b，避免挤占 embedding 的显存）。
 */
@Component
public class OllamaQueryRewriteClient implements QueryRewriteClient {

    /**
     * 固化 prompt：只输出一条检索 query，保留编号/专有名词原样、补全指代、去口语化，不解释。
     */
    static final String PROMPT_TEMPLATE = """
            你是检索查询改写器。把用户问题改写成一条适合向量/关键词检索的中文查询语句。
            要求：
            1. 保留原文中的专有名词、产品名、编号（如 ZX-9981）原样，不得改写或翻译；
            2. 补全指代词（它/这个/那个/上面说的）所指代的对象；
            3. 去掉“请问/帮我/一下/怎么弄”等口语化成分；
            4. 只输出改写后的查询本身，不要输出解释、引号或前后缀。

            用户问题：%s
            改写结果：""";

    private final ObjectMapper objectMapper;
    private final RetrievalProperties props;
    private final HttpClient http;

    public OllamaQueryRewriteClient(ObjectMapper objectMapper, RetrievalProperties props) {
        this.objectMapper = objectMapper;
        this.props = props;
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(Math.min(200,
                        props.getQueryRewrite().getTimeoutMs())))
                .build();
    }

    @Override
    public String rewrite(String query) throws Exception {
        RetrievalProperties.QueryRewrite cfg = props.getQueryRewrite();
        String prompt = String.format(PROMPT_TEMPLATE, query);
        String body = objectMapper.writeValueAsString(Map.of(
                "model", cfg.getModel(),
                "prompt", prompt,
                "stream", false,
                "keep_alive", cfg.getKeepAlive(),
                "options", Map.of("temperature", 0, "num_predict", cfg.getNumPredict())));

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(cfg.getEndpoint() + "/api/generate"))
                .timeout(Duration.ofMillis(cfg.getTimeoutMs()))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();

        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            throw new IllegalStateException("ollama rewrite HTTP " + response.statusCode());
        }
        JsonNode node = objectMapper.readTree(response.body());
        String text = node.path("response").asString("");
        if (text.isBlank()) {
            throw new IllegalStateException("ollama rewrite empty response");
        }
        return text;
    }
}