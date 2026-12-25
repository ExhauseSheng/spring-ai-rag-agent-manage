package com.example.ragagent.manage.admin.ocr;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * P2：health 只报“有证据”的设备。
 *
 * <p>只有 `device_verified=cuda` 且 `model_loaded=true` 才允许就绪；
 * `device_verified=unknown`（加载完成但没有 GPU 使用证据）必须 FAIL（走 kill），
 * `cpu` 立即 FAIL。旧 sidecar 只有 `device` 字段时回落兼容。</p>
 */
class OcrSidecarHealthVerdictTest {

    @Test
    void preLoadUnknownWaitsInsteadOfClaimingCuda() {
        OcrSidecarLauncher.HealthDecision d =
                OcrSidecarLauncher.evaluateHealth("unknown", false, null);
        assertThat(d.verdict()).isEqualTo(OcrSidecarLauncher.HealthVerdict.WAIT);
    }

    @Test
    void loadedUnknownMustFailWithEvidenceMessage() {
        OcrSidecarLauncher.HealthDecision d =
                OcrSidecarLauncher.evaluateHealth("unknown", true, null);
        assertThat(d.verdict()).isEqualTo(OcrSidecarLauncher.HealthVerdict.FAIL);
        assertThat(d.reason())
                .contains("device_verified=unknown")
                .contains("无 GPU 使用证据");
    }

    @Test
    void loadedCudaIsReady() {
        OcrSidecarLauncher.HealthDecision d =
                OcrSidecarLauncher.evaluateHealth("cuda", true, null);
        assertThat(d.verdict()).isEqualTo(OcrSidecarLauncher.HealthVerdict.READY);
    }

    @Test
    void loadedCpuFailsImmediately() {
        OcrSidecarLauncher.HealthDecision d =
                OcrSidecarLauncher.evaluateHealth("cpu", true, null);
        assertThat(d.verdict()).isEqualTo(OcrSidecarLauncher.HealthVerdict.FAIL);
        assertThat(d.reason()).contains("device_verified=cpu");
    }

    @Test
    void loadErrorFailsEvenBeforeDeviceCheck() {
        OcrSidecarLauncher.HealthDecision d =
                OcrSidecarLauncher.evaluateHealth("cuda", true, "cuDNN 初始化失败：目录不存在");
        assertThat(d.verdict()).isEqualTo(OcrSidecarLauncher.HealthVerdict.FAIL);
        assertThat(d.reason()).contains("cuDNN 初始化失败");
    }

    @Test
    void oldSidecarWithoutVerifiedFieldIsNotTrusted() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        JsonNode oldShape = mapper.readTree("{\"device\":\"cuda\",\"model_loaded\":true}");
        // 旧字段会撒谎：没有 device_verified 就当 unknown，加载完成也 FAIL
        assertThat(OcrSidecarLauncher.verifiedFrom(oldShape)).isEqualTo("unknown");
        assertThat(OcrSidecarLauncher.evaluateHealth(
                OcrSidecarLauncher.verifiedFrom(oldShape), true, null).verdict())
                .isEqualTo(OcrSidecarLauncher.HealthVerdict.FAIL);

        JsonNode newShape = mapper.readTree(
                "{\"device\":\"unknown\",\"device_verified\":\"cuda\"}");
        assertThat(OcrSidecarLauncher.verifiedFrom(newShape)).isEqualTo("cuda");
    }
}