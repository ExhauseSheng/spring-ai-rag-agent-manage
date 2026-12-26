package com.example.ragagent.manage.admin.ocr;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/**
 * 3-C：指纹换成真值（Paddle 管线已删），厂商/模型名不进常量；fake 独立串。
 */
class OcrEngineVersionTest {

    @Test
    void currentVersionIsVisionFamilyAndNotLegacyPaddleString() {
        assertThat(OcrEngineVersion.CURRENT).isEqualTo("vision-openai-ocr-v1");
        assertThat(OcrEngineVersion.CURRENT).isNotEqualTo("paddle-gpu-3.3.1-tblcluster-v1");
        assertThat(OcrEngineVersion.CURRENT.toLowerCase()).doesNotContain("deepseek", "qwen", "glm");
    }

    @Test
    void fakeUsesIndependentFingerprintAndModeMapping() {
        assertThat(OcrEngineVersion.FAKE).isEqualTo("fake-v1");
        assertThat(OcrEngineVersion.forMode(OcrProperties.Mode.FAKE)).isEqualTo("fake-v1");
        assertThat(OcrEngineVersion.forMode(OcrProperties.Mode.VISION))
                .isEqualTo(OcrEngineVersion.CURRENT);
        assertThat(OcrEngineVersion.forMode(OcrProperties.Mode.REMOTE))
                .isEqualTo(OcrEngineVersion.CURRENT);
    }
}