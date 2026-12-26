package com.example.ragagent.manage.admin.ocr;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * 视觉大模型 OCR（批 3-C）：OpenAI 兼容 {@code POST {base-url}/chat/completions}。
 *
 * <p><b>不绑厂商</b>：base-url/model/api-key/prompt/extra-body 全部来自
 * {@code app.ocr.vision.*}，代码里没有任何厂商域名或模型名。{@code extra-body} 原样透传
 * 厂商私有字段（例如关思考的 {@code thinking:{type:disabled}}）。</p>
 *
 * <p>骨架与 {@link OcrRemoteEngine} 相同：JDK {@code HttpClient} + Jackson，无新依赖。</p>
 */
public class VisionOcrEngine implements OcrEngine {

    private final OcrProperties.Vision cfg;
    private final ObjectMapper mapper;
    private final HttpClient http;

    public VisionOcrEngine(OcrProperties props, ObjectMapper mapper) {
        this.cfg = props.getVision();
        this.mapper = mapper;
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(Math.max(1, cfg.getTimeoutMs())))
                .build();
    }

    @Override
    public String name() {
        return "vision";
    }

    @Override
    public float renderDpi() {
        return cfg.getDpi();
    }

    @Override
    public OcrPageResult recognize(OcrPageRequest request) {
        long begin = System.nanoTime();
        String body = buildBody(request);
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(chatUrl()))
                .timeout(Duration.ofMillis(Math.max(1, cfg.getTimeoutMs())))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        String apiKey = cfg.getApiKey();
        if (apiKey != null && !apiKey.isBlank()) {
            builder.header("Authorization", "Bearer " + apiKey.strip());
        }

        HttpResponse<String> response;
        try {
            response = http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new OcrEngineException("OCR vision 请求被中断", true, e);
        } catch (Exception e) {
            throw new OcrEngineException("OCR vision 请求失败：" + e.getMessage(), true, e);
        }

        int status = response.statusCode();
        if (status != 200) {
            // 401/403/400 是配置/鉴权/参数错误：fail-fast，不重试（重试只会烧钱并延迟报错）；
            // 429/5xx 可重试。
            boolean retryable = status == 429 || status >= 500;
            throw new OcrEngineException("OCR vision HTTP " + status + "：" + truncate(response.body()),
                    retryable);
        }

        String content = parseContent(response.body());
        if (content == null || content.isBlank()) {
            // 绝不返回空文本冒充成功
            throw new OcrEngineException("OCR vision 返回空 content（choices[0].message.content）", true);
        }
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - begin);
        return new OcrPageResult(request.pageNo(), content, Math.max(0L, elapsedMs));
    }

    private String buildBody(OcrPageRequest request) {
        ObjectNode root = mapper.createObjectNode();
        // extra-body 先写入（全量透传），标准字段随后覆盖，避免厂商私有字段破坏协议字段。
        for (Map.Entry<String, Object> e : cfg.getExtraBody().entrySet()) {
            root.set(e.getKey(), mapper.valueToTree(e.getValue()));
        }
        root.put("model", cfg.getModel());
        root.put("temperature", cfg.getTemperature());
        root.put("max_tokens", cfg.getMaxTokens());

        ArrayNode messages = root.putArray("messages");
        ObjectNode system = messages.addObject();
        system.put("role", "system");
        system.put("content", cfg.getPrompt());

        ObjectNode user = messages.addObject();
        user.put("role", "user");
        ArrayNode parts = user.putArray("content");
        ObjectNode text = parts.addObject();
        text.put("type", "text");
        text.put("text", "请逐字转录这一页图片的全部文字。");
        ObjectNode image = parts.addObject();
        image.put("type", "image_url");
        ObjectNode imageUrl = image.putObject("image_url");
        imageUrl.put("url", "data:image/png;base64,"
                + Base64.getEncoder().encodeToString(request.image()));
        try {
            return mapper.writeValueAsString(root);
        } catch (Exception e) {
            throw new OcrEngineException("OCR vision 请求序列化失败：" + e.getMessage(), false, e);
        }
    }

    private String parseContent(String responseBody) {
        JsonNode node;
        try {
            node = mapper.readTree(responseBody);
        } catch (Exception e) {
            throw new OcrEngineException("OCR vision 响应不是合法 JSON：" + truncate(responseBody), true, e);
        }
        JsonNode choices = node.path("choices");
        if (!choices.isArray() || choices.isEmpty()) {
            return null;
        }
        return choices.get(0).path("message").path("content").asText(null);
    }

    private String chatUrl() {
        String base = cfg.getBaseUrl() == null ? "" : cfg.getBaseUrl().strip();
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        return base + "/chat/completions";
    }

    private static String truncate(String s) {
        if (s == null) {
            return "";
        }
        return s.length() <= 300 ? s : s.substring(0, 300) + "…";
    }
}