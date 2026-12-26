package com.example.ragagent.manage.admin.ocr;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Set;

import org.junit.jupiter.api.Test;

import tools.jackson.databind.ObjectMapper;

/** 批 3-A：mode 是唯一入口；remote+空 endpoint 必须启动失败，fake 正常装配。 */
class OcrEngineConfigTest {

    private final OcrEngineConfig config = new OcrEngineConfig();
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void remoteWithBlankEndpointFailsFastWithActionableMessage() {
        OcrProperties props = new OcrProperties();
        props.setMode(OcrProperties.Mode.REMOTE);
        props.setEndpoint("");

        assertThatThrownBy(() -> config.ocrEngine(props, mapper))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("app.ocr.endpoint");
    }

    @Test
    void visionDefaultMissingApiKeyFailsFastWithKeyName() {
        OcrProperties props = new OcrProperties(); // 默认 mode=vision，配置为空

        assertThat(props.getMode()).isEqualTo(OcrProperties.Mode.VISION);
        assertThatThrownBy(() -> config.ocrEngine(props, mapper))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("app.ocr.vision.api-key");
    }

    @Test
    void visionConfiguredBuildsEngineWithConfiguredDpi() {
        OcrProperties props = new OcrProperties();
        props.getVision().setApiKey("test-key");
        props.getVision().setBaseUrl("http://127.0.0.1:18080");
        props.getVision().setModel("test-vl");
        props.getVision().setDpi(200);

        OcrEngine engine = config.ocrEngine(props, mapper);

        assertThat(engine.name()).isEqualTo("vision");
        assertThat(engine.renderDpi()).isEqualTo(200f);
    }

    @Test
    void remoteWithEndpointBuildsRemoteEngine() {
        OcrProperties props = new OcrProperties();
        props.setMode(OcrProperties.Mode.REMOTE);
        props.setEndpoint("http://127.0.0.1:18020");

        OcrEngine engine = config.ocrEngine(props, mapper);

        assertThat(engine.name()).isEqualTo("remote");
    }

    @Test
    void offModeBuildsDisabledEngineThatNeverFabricatesData() {
        OcrProperties props = new OcrProperties();
        props.setMode(OcrProperties.Mode.OFF);

        OcrEngine engine = config.ocrEngine(props, mapper);

        assertThat(engine.name()).isEqualTo("off");
        assertThat(props.isEnabled()).isFalse();
        assertThatThrownBy(() -> engine.recognize(
                new OcrPageRequest(1, new byte[] {1}, "image/png", null)))
                .isInstanceOf(OcrEngineException.class)
                .hasMessageContaining("OCR 已关闭")
                .satisfies(e -> assertThat(((OcrEngineException) e).isRetryable()).isFalse());
    }

    @Test
    void fakeBuildsDeterministicEngineWithInjectedFailPages() {
        OcrProperties props = new OcrProperties();
        props.setMode(OcrProperties.Mode.FAKE);
        props.getFake().setFailPages(Set.of(3));

        OcrEngine engine = config.ocrEngine(props, mapper);

        assertThat(engine.name()).isEqualTo("fake");
        assertThatThrownBy(() -> engine.recognize(
                new OcrPageRequest(3, new byte[] {1}, "image/png", null)))
                .isInstanceOf(OcrEngineException.class)
                .hasMessageContaining("page=3");
    }
}