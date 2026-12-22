package com.example.ragagent.manage.admin.ocr;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import com.example.ragagent.manage.admin.gpu.GpuSnapshot;
import com.example.ragagent.manage.admin.gpu.OcrGpuProbe;

/**
 * P1.2-S39：OCR 准入只看宿主 nvidia-smi（OCR 侧车未起是设计态）。
 */
class OcrGpuProbeTest {

    @Test
    void reportsHostFreeAsCudaWhenNvidiaSmiWorks() {
        OcrGpuProbe probe = new OcrGpuProbe(() -> 4858);

        GpuSnapshot s = probe.refreshNow();

        assertThat(s.hostFreeMib()).isEqualTo(4858);
        assertThat(s.hostFreeMib()).isEqualTo(s.freeMib()); // 侧车字段为空，不得误用 min
        assertThat(s.device()).isEqualTo("cuda");
        assertThat(s.sidecarUp()).isTrue();
    }

    @Test
    void marksHostUnavailableWhenProbeFails() {
        OcrGpuProbe probe = new OcrGpuProbe(() -> null);

        GpuSnapshot s = probe.refreshNow();

        assertThat(s.hostFreeMib()).isNull();
        assertThat(s.device()).isEqualTo("unknown");
        assertThat(s.sidecarUp()).isFalse();
    }
}