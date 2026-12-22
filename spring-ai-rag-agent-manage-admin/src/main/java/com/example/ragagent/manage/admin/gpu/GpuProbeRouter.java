package com.example.ragagent.manage.admin.gpu;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 按用途路由探测源（P1.2-S39）。
 *
 * <p>RERANK → rerank 侧车 {@link GpuProbe}（含 device/model_loaded/free_mib）；
 * OCR → 宿主 {@link OcrGpuProbe}（OCR 进程由我们起，准入时侧车必然不在）。</p>
 */
@Component
public class GpuProbeRouter {

    private final GpuProbeSource rerankProbe;
    private final GpuProbeSource ocrProbe;

    @Autowired
    public GpuProbeRouter(GpuProbe rerankProbe, OcrGpuProbe ocrProbe) {
        this((GpuProbeSource) rerankProbe, (GpuProbeSource) ocrProbe);
    }

    /** 测试/内部复用：允许任意两个同接口桩。 */
    public GpuProbeRouter(GpuProbeSource rerankProbe, GpuProbeSource ocrProbe) {
        this.rerankProbe = rerankProbe;
        this.ocrProbe = ocrProbe;
    }

    public GpuSnapshot snapshot(GpuPurpose purpose) {
        return source(purpose).snapshot();
    }

    public GpuSnapshot refreshNow(GpuPurpose purpose) {
        return source(purpose).refreshNow();
    }

    public void refreshAsync(GpuPurpose purpose) {
        source(purpose).refreshAsync();
    }

    private GpuProbeSource source(GpuPurpose purpose) {
        return purpose == GpuPurpose.OCR ? ocrProbe : rerankProbe;
    }
}