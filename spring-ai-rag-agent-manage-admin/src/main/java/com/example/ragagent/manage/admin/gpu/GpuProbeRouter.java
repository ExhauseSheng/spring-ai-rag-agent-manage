package com.example.ragagent.manage.admin.gpu;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 探测源路由（P1.2-S39；3-B 起只剩 rerank 侧车一个来源）。
 *
 * <p>OCR 已不占本地显存，宿主探测（{@code OcrGpuProbe}）随侧车一起删除。</p>
 */
@Component
public class GpuProbeRouter {

    private final GpuProbeSource probe;

    @Autowired
    public GpuProbeRouter(GpuProbe probe) {
        this.probe = probe;
    }

    /** 测试/内部复用：任意同接口桩。 */
    public GpuProbeRouter(GpuProbeSource probe) {
        this.probe = probe;
    }

    public GpuSnapshot snapshot() {
        return probe.snapshot();
    }

    public GpuSnapshot refreshNow() {
        return probe.refreshNow();
    }

    public void refreshAsync() {
        probe.refreshAsync();
    }
}