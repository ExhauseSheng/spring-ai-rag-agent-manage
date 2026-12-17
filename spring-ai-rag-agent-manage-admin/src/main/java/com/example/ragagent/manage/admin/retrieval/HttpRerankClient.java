package com.example.ragagent.manage.admin.retrieval;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Component;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * {@link RerankClient} 的本地 sidecar 实现（G2）：POST {endpoint}/rerank，
 * 入参 {"query","documents"}，出参 {"scores":[...]}。
 *
 * <p>纯 JDK {@link HttpClient}（零新增依赖）；超时取 app.retrieval.rerank.timeout-ms。
 * 非 200 / 解析失败 / 条数不匹配一律抛异常，交给 RerankService 降级。</p>
 */
@Component
public class HttpRerankClient implements RerankClient {

    private final ObjectMapper objectMapper;
    private final RetrievalProperties props;
    private final HttpClient http;

    public HttpRerankClient(ObjectMapper objectMapper, RetrievalProperties props) {
        this.objectMapper = objectMapper;
        this.props = props;
        this.http = HttpClient.newBuilder()
                // 连接超时小于请求超时，sidecar 未启动时尽快失败并进入熔断计数
                .connectTimeout(Duration.ofMillis(Math.min(500, props.getRerank().getTimeoutMs())))
                .build();
    }

    @Override
    public List<Double> score(String query, List<String> documents) throws Exception {
        // 单段截断：按句边界取不超过 max-doc-chars 的最长完整句片段（默认 512 字符）。
        // S5 实测 160 字硬截断会把答案 span 切出送检文本（D05: -0.227 vs +2.176；18/25 题 span 在 160 字外），
        // 因此默认 512 + 句边界；首句本身超长才硬截断。
        int maxDocChars = props.getRerank().getMaxDocChars();
        List<String> truncated = new ArrayList<>(documents.size());
        for (String d : documents) {
            truncated.add(truncateAtSentence(d, maxDocChars));
        }
        String body = objectMapper.writeValueAsString(
                Map.of("query", query == null ? "" : query, "documents", truncated));
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(props.getRerank().getEndpoint() + "/rerank"))
                .timeout(Duration.ofMillis(props.getRerank().getTimeoutMs()))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();

        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            throw new IllegalStateException("rerank sidecar HTTP " + response.statusCode());
        }
        JsonNode node = objectMapper.readTree(response.body()).path("scores");
        if (!node.isArray()) {
            throw new IllegalStateException("rerank sidecar response missing scores[]");
        }
        List<Double> scores = new ArrayList<>(node.size());
        for (JsonNode s : node) {
            scores.add(s.asDouble());
        }
        if (scores.size() != documents.size()) {
            throw new IllegalStateException("rerank score count mismatch: "
                    + scores.size() + " vs " + documents.size());
        }
        return scores;
    }

    /**
     * 按句边界截断：取不超过 {@code maxChars} 的最长完整句片段；找不到句末标点（或首句本身超长）
     * 时硬截断。句末标点：中文 。！？； 与英文 .!?; 以及换行（换行视为句边界）。
     *
     * <p>目的（S5 实测）：硬截 160 字会把答案 span 切出送检文本（D05 同一 chunk -0.227 vs +2.176），
     * 按句边界 + 512 字可保留完整语义单元。</p>
     */
    static String truncateAtSentence(String text, int maxChars) {
        if (text == null) {
            return "";
        }
        if (text.length() <= maxChars) {
            return text;
        }
        int cut = -1;
        for (int i = 0; i < maxChars; i++) {
            char c = text.charAt(i);
            if (c == '\n' || c == '。' || c == '！' || c == '？' || c == '；'
                    || c == '.' || c == '!' || c == '?' || c == ';') {
                cut = i + 1;
            }
        }
        return text.substring(0, cut > 0 ? cut : maxChars);
    }
}