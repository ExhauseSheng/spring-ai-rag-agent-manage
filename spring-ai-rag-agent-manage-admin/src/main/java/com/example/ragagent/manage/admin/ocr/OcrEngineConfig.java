package com.example.ragagent.manage.admin.ocr;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import tools.jackson.databind.ObjectMapper;

/**
 * 按 {@code app.ocr.mode} 装配唯一 {@link OcrEngine}（批 3-A：配置唯一入口）。
 *
 * <p><b>默认 {@code vision}</b>（主线；本批适配器未接入 ⇒ 启动失败，绝不静默降级）。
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
            // 批 3-A 追加：预留给下一批的视觉大模型主线，先 fail-fast（绝不静默降级）。
            throw new IllegalStateException(OcrProperties.VISION_NOT_READY_MESSAGE);
        }
        String endpoint = props.getEndpoint();
        if (endpoint == null || endpoint.isBlank()) {
            throw new IllegalStateException(OcrProperties.MISSING_ENDPOINT_MESSAGE);
        }
        return new OcrRemoteEngine(props, mapper);
    }
}