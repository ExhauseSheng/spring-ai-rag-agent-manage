package com.example.ragagent.manage.admin.ocr;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import tools.jackson.databind.ObjectMapper;

/**
 * 按 {@code app.ocr.mode} 装配唯一 {@link OcrEngine}（批 3-A：配置唯一入口）。
 *
 * <p><b>默认 {@code vision}</b>（视觉大模型主线，OpenAI 兼容；配置缺失 ⇒ 启动失败，绝不静默降级）。
 * {@code remote}：企业内网 HTTP，必须配 {@code app.ocr.endpoint} 否则启动失败；
 * {@code fake}：本地内置确定性实现（零 GPU/零联网）；{@code off}：运维关停（占位引擎）。</p>
 */
@Configuration
public class OcrEngineConfig {

    @Bean
    public OcrEngine ocrEngine(OcrProperties props, ObjectMapper mapper) {
        if (props.getMode() == OcrProperties.Mode.OFF) {
            return new OcrDisabledEngine();
        }
        if (props.getMode() == OcrProperties.Mode.FAKE) {
            return new OcrFakeEngine(props.getFake().getFailPages());
        }
        if (props.getMode() == OcrProperties.Mode.VISION) {
            return visionEngine(props, mapper);
        }
        String endpoint = props.getEndpoint();
        if (endpoint == null || endpoint.isBlank()) {
            throw new IllegalStateException(OcrProperties.MISSING_ENDPOINT_MESSAGE);
        }
        return new OcrRemoteEngine(props, mapper);
    }

    /** vision 配置校验（错误消息必须点名具体键，运维才可行动）。 */
    private static OcrEngine visionEngine(OcrProperties props, ObjectMapper mapper) {
        OcrProperties.Vision cfg = props.getVision();
        if (cfg.getApiKey() == null || cfg.getApiKey().isBlank()) {
            throw new IllegalStateException(
                    "OCR vision 模式必须配置 app.ocr.vision.api-key（当前为空）");
        }
        if (cfg.getBaseUrl() == null || cfg.getBaseUrl().isBlank()) {
            throw new IllegalStateException(
                    "OCR vision 模式必须配置 app.ocr.vision.base-url（当前为空）");
        }
        if (cfg.getModel() == null || cfg.getModel().isBlank()) {
            throw new IllegalStateException(
                    "OCR vision 模式必须配置 app.ocr.vision.model（当前为空）");
        }
        if (cfg.getDpi() < 72 || cfg.getDpi() > 300) {
            throw new IllegalStateException(
                    "app.ocr.vision.dpi 必须在 72~300 之间（当前 " + cfg.getDpi() + "）");
        }
        return new VisionOcrEngine(props, mapper);
    }
}
