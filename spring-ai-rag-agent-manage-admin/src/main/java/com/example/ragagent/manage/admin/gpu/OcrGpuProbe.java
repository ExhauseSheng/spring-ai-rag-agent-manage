package com.example.ragagent.manage.admin.gpu;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import jakarta.annotation.PreDestroy;

/**
 * OCR 准入用的<b>宿主</b>显存探针（P1.2-S39）。
 *
 * <p>OCR 侧车由应用按租约起停，准入时它必然还没起；若复用 rerank 的 {@link GpuProbe}
 * 会得到 {@code sidecar_unreachable} 并永久拒绝（鸡生蛋）。因此这里只看宿主 nvidia-smi：
 * 有可用 free 即视为 host GPU 可用。OCR 侧车起来后，设备校验由 {@code OcrSidecarLauncher}
 * 读它自己的 {@code /health} 完成。</p>
 *
 * <p>本快照的 {@code sidecarUp/device} 仅作为“宿主 GPU 可用”的标记；OCR 判定不得依赖
 * rerank 侧车的字段。</p>
 */
@Component
public class OcrGpuProbe implements GpuProbeSource {

    private final HostVramProbe hostVramProbe;
    private final ExecutorService executor;

    private volatile GpuSnapshot snapshot = GpuSnapshot.unknown();

    @Autowired
    public OcrGpuProbe(HostVramProbe hostVramProbe) {
        this.hostVramProbe = hostVramProbe;
        this.executor = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "ocr-gpu-probe");
            t.setDaemon(true);
            return t;
        });
    }

    @Override
    public GpuSnapshot snapshot() {
        return snapshot;
    }

    @Override
    public void refreshAsync() {
        executor.execute(this::refreshNow);
    }

    @Override
    public GpuSnapshot refreshNow() {
        long now = System.currentTimeMillis();
        Integer hostFree = hostVramProbe.freeMib();
        boolean hostOk = hostFree != null;
        GpuSnapshot next = new GpuSnapshot(true, now, hostOk,
                hostOk ? "cuda" : "unknown", null, hostOk, null, hostFree, null,
                hostOk ? "host_probe_ok" : "host_probe_failed");
        this.snapshot = next;
        return next;
    }

    @PreDestroy
    public void shutdown() {
        executor.shutdownNow();
    }
}