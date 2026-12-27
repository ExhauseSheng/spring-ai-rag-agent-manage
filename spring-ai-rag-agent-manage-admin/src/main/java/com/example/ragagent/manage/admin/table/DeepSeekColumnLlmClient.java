package com.example.ragagent.manage.admin.table;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Component;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * A5 LLM 兜底：DeepSeek OpenAI 兼容端点（默认关，仅 particular 低置信列）。
 *
 * <p>请求体只包含 {@code headerText} 与 3 个**已脱敏**样例；非 200 只报状态码，不读响应体，
 * 不把表头/样例写进任何日志。</p>
 */
@Component
public class DeepSeekColumnLlmClient implements ColumnDictionaryLlmClient {

    private static final java.util.Set<String> TYPES = java.util.Set.of(
            "TEXT", "NUMBER", "MONEY", "DATE", "DATETIME", "BOOL");
    private static final java.util.Set<String> GROUPS = java.util.Set.of(
            "TIME", "ID", "DIM", "MEASURE", "TEXT", "BOOL");

    private final ObjectMapper objectMapper;
    private final TableDictionaryProperties props;
    private final HttpClient http;

    public DeepSeekColumnLlmClient(ObjectMapper objectMapper, TableDictionaryProperties props) {
        this.objectMapper = objectMapper;
        this.props = props;
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(Math.min(500,
                        Math.max(1, props.getLlm().getTimeoutMs()))))
                .build();
    }

    @Override
    public String provider() {
        return "deepseek";
    }

    @Override
    public Suggestion suggest(String headerText, List<String> maskedSamples) throws Exception {
        TableDictionaryProperties.Llm cfg = props.getLlm();
        if (cfg.getApiKey() == null || cfg.getApiKey().isBlank()) {
            throw new ColumnLlmException("missing-api-key");
        }
        ObjectNode root = objectMapper.createObjectNode();
        root.put("model", cfg.getModel());
        root.put("temperature", 0);
        root.put("max_tokens", 200);
        root.put("stream", false);
        ArrayNode messages = root.putArray("messages");
        ObjectNode system = messages.addObject();
        system.put("role", "system");
        system.put("content", "You normalize spreadsheet column headers. Given one header and up to "
                + "three sample values, answer strict JSON only: "
                + "{\"canonical\":\"...\",\"type\":\"TEXT|NUMBER|MONEY|DATE|DATETIME|BOOL\","
                + "\"group\":\"TIME|ID|DIM|MEASURE|TEXT|BOOL\",\"confidence\":0.0}");
        ObjectNode user = messages.addObject();
        user.put("role", "user");
        user.put("content", userPrompt(headerText, maskedSamples));
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(trim(cfg.getBaseUrl()) + "/chat/completions"))
                .timeout(Duration.ofMillis(Math.max(1, cfg.getTimeoutMs())))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + cfg.getApiKey().strip())
                .POST(HttpRequest.BodyPublishers.ofString(
                        objectMapper.writeValueAsString(root), StandardCharsets.UTF_8))
                .build();
        HttpResponse<String> response;
        try {
            response = http.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (java.io.IOException e) {
            throw new ColumnLlmException("io", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ColumnLlmException("interrupted", e);
        }
        if (response.statusCode() != 200) {
            throw new ColumnLlmException("http-" + response.statusCode());
        }
        String content = objectMapper.readTree(response.body())
                .path("choices").path(0).path("message").path("content").asString("");
        return parse(content);
    }

    static String userPrompt(String headerText, List<String> samples) {
        StringBuilder text = new StringBuilder("header: ").append(headerText).append('\n');
        text.append("samples:");
        for (int i = 0; i < samples.size(); i++) {
            text.append(i == 0 ? " " : " | ").append(samples.get(i));
        }
        return text.toString();
    }

    Suggestion parse(String content) {
        if (content == null || content.isBlank()) {
            throw new ColumnLlmException("empty-response");
        }
        String text = content.strip();
        int start = text.indexOf('{');
        int end = text.lastIndexOf('}');
        if (start < 0 || end <= start) {
            throw new ColumnLlmException("unparseable");
        }
        JsonNode node;
        try {
            node = objectMapper.readTree(text.substring(start, end + 1));
        } catch (Exception e) {
            throw new ColumnLlmException("unparseable", e);
        }
        String type = node.path("type").asString("").strip().toUpperCase(java.util.Locale.ROOT);
        String group = node.path("group").asString("").strip().toUpperCase(java.util.Locale.ROOT);
        if (!TYPES.contains(type) || !GROUPS.contains(group)) {
            throw new ColumnLlmException("enum-violation");
        }
        String canonical = node.path("canonical").asString("").strip();
        double confidence = Math.min(0.75, Math.max(0.0, node.path("confidence").asDouble(0.0)));
        return new Suggestion(canonical.length() > 128 ? canonical.substring(0, 128) : canonical,
                type, group, confidence);
    }

    private static String trim(String url) {
        String value = url == null ? "" : url.strip();
        while (value.endsWith("/")) {
            value = value.substring(0, value.length() - 1);
        }
        return value;
    }
}