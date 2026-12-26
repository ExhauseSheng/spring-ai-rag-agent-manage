package com.example.ragagent.manage.admin.ocr;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 企业内网 OCR 的 HTTP 引擎（批 3-A）。
 *
 * <p><b>线路契约（我们自己定，不照搬厂商）</b>：{@code POST {endpoint}/ocr}，JSON
 * {@code {page_no, image_base64, content_type?, lang?}} → {@code {page_no?, markdown}}。
 * 与既有 {@code OcrSidecarClient} 的路径/字段保持兼容；额外字段对旧服务是无害的。</p>
 *
 * <p>{@code app.ocr.api-key} 非空时带 {@code Authorization: Bearer <key>}；键值绝不落日志。</p>
 */
public class OcrRemoteEngine implements OcrEngine {

    private final OcrProperties props;
    private final ObjectMapper mapper;
    private final HttpClient http;

    public OcrRemoteEngine(OcrProperties props, ObjectMapper mapper) {
        this.props = props;
        this.mapper = mapper;
        int timeout = Math.max(1, props.getPageTimeoutMs());
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(Math.min(timeout, 3_000)))
                .build();
    }

    @Override
    public String name() {
        return "remote";
    }

    @Override
    public OcrPageResult recognize(OcrPageRequest request) {
        long begin = System.nanoTime();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("page_no", request.pageNo());
        payload.put("image_base64", Base64.getEncoder().encodeToString(request.image()));
        if (request.contentType() != null && !request.contentType().isBlank()) {
            payload.put("content_type", request.contentType());
        }
        if (request.lang() != null && !request.lang().isBlank()) {
            payload.put("lang", request.lang());
        }
        String body;
        try {
            body = mapper.writeValueAsString(payload);
        } catch (Exception e) {
            throw new OcrEngineException("OCR remote 请求序列化失败：" + e.getMessage(), e);
        }

        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(ocrUrl()))
                .timeout(Duration.ofMillis(Math.max(1, props.getPageTimeoutMs())))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        String apiKey = props.getApiKey();
        if (apiKey != null && !apiKey.isBlank()) {
            builder.header("Authorization", "Bearer " + apiKey.strip());
        }

        HttpResponse<String> response;
        try {
            response = http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new OcrEngineException("OCR remote 请求被中断", e);
        } catch (Exception e) {
            throw new OcrEngineException("OCR remote 请求失败：" + e.getMessage(), e);
        }
        if (response.statusCode() != 200) {
            // 4xx（除 429）是配置/鉴权错误：重试只会白等，标不可重试立即失败；
            // 5xx/429（限流）仍可重试。
            int status = response.statusCode();
            boolean retryable = status >= 500 || status == 429;
            throw new OcrEngineException("OCR remote HTTP " + status
                    + "：" + truncate(response.body()), retryable);
        }

        JsonNode node;
        try {
            node = mapper.readTree(response.body());
        } catch (Exception e) {
            throw new OcrEngineException("OCR remote 响应不是合法 JSON：" + truncate(response.body()), e);
        }
        int pageNo = node.path("page_no").asInt(request.pageNo());
        String markdown = node.path("markdown").asText("");
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - begin);
        return new OcrPageResult(pageNo, markdown, Math.max(0L, elapsedMs));
    }

    private String ocrUrl() {
        return trimTrailingSlash(props.getEndpoint()) + "/ocr";
    }

    private static String trimTrailingSlash(String value) {
        String v = value.strip();
        while (v.endsWith("/")) {
            v = v.substring(0, v.length() - 1);
        }
        return v;
    }

    private static String truncate(String s) {
        if (s == null) {
            return "";
        }
        return s.length() <= 300 ? s : s.substring(0, 300) + "…";
    }
}