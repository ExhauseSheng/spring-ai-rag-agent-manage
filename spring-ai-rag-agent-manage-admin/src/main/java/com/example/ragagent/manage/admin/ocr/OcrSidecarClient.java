package com.example.ragagent.manage.admin.ocr;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;

import org.springframework.stereotype.Component;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** OCR 侧车 HTTP 客户端（POST /ocr，base64 PNG）。 */
@Component
public class OcrSidecarClient {

    public record PageResult(String text, String markdown, boolean table) {
    }

    private final OcrProperties props;
    private final ObjectMapper mapper;
    private final HttpClient http;

    public OcrSidecarClient(OcrProperties props, ObjectMapper mapper) {
        this.props = props;
        this.mapper = mapper;
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(500))
                .build();
    }

    public PageResult ocr(int pageNo, byte[] png) throws Exception {
        String body = mapper.writeValueAsString(Map.of(
                "image_base64", Base64.getEncoder().encodeToString(png),
                "page_no", pageNo));
        HttpRequest request = HttpRequest.newBuilder(
                        URI.create(props.getEndpoint() + "/ocr"))
                .timeout(Duration.ofMillis(props.getPageTimeoutMs()))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            throw new IllegalStateException("OCR sidecar HTTP " + response.statusCode());
        }
        JsonNode node = mapper.readTree(response.body());
        String markdown = node.path("markdown").asText("");
        String text = node.path("text").asText("");
        boolean table = node.path("table").asBoolean(false);
        return new PageResult(text, markdown, table);
    }
}