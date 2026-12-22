package com.example.ragagent.manage.admin.gpu;

/**
 * 一次显卡探测的不可变快照（P1.2-S41）。
 *
 * <p><b>空闲显存取两者最小值</b>（S41 真机实测，2026-12-22）：sidecar 自报的
 * {@code torch.cuda.mem_get_info()} 在 Windows WDDM 下会高估可用量——
 * 装载 GPU rerank 后实测 sidecar 报 {@code free_mib=4014}，而 nvidia-smi 只报 2329；
 * 若只看 sidecar，3400 阈值会误放行。两者都有时取 min，未知时不猜。</p>
 *
 * @param gpuEnabled     探测时 app.gpu.enabled
 * @param probedAtMs     探测完成时间戳；0 = 从未成功探测（probe_pending）
 * @param sidecarUp      /health 是否 200
 * @param device         sidecar 自报设备（cuda / cpu / unknown）
 * @param dtype          sidecar 自报精度
 * @param cudaAvailable  sidecar 自报 torch.cuda.is_available()
 * @param sidecarFreeMib sidecar 自报空闲显存（MiB，可为 null：老侧车未提供）
 * @param hostFreeMib    宿主 nvidia-smi 空闲显存（MiB，可为 null）
 * @param modelLoaded    sidecar 自报 rerank 模型是否已常驻；null（老侧车）= 按未装载处理（保守）
 * @param detail         状态说明（ok / 错误摘要）
 */
public record GpuSnapshot(boolean gpuEnabled, long probedAtMs, boolean sidecarUp,
                          String device, String dtype, Boolean cudaAvailable,
                          Integer sidecarFreeMib, Integer hostFreeMib, Boolean modelLoaded,
                          String detail) {

    /** 未探测过的初始快照。 */
    public static GpuSnapshot unknown() {
        return new GpuSnapshot(true, 0L, false, "unknown", null, null, null, null, null,
                "probe_pending");
    }

    /** app.gpu.enabled=false 时的快照（仲裁器在此之前已放行，不参与判定）。 */
    public static GpuSnapshot disabled() {
        return new GpuSnapshot(false, 0L, false, "disabled", null, false, null, null, null,
                "app.gpu.enabled=false");
    }

    /** 模型是否已常驻；老侧车没报该字段时按未装载处理（宁可拒绝，不抢先塞）。 */
    public boolean modelIsLoaded() {
        return Boolean.TRUE.equals(modelLoaded);
    }

    /** 空闲显存：两者都有取 min（WDDM 下 sidecar 会高估）；都无 → null（未知即拒绝）。 */
    public Integer freeMib() {
        if (sidecarFreeMib == null) {
            return hostFreeMib;
        }
        if (hostFreeMib == null) {
            return sidecarFreeMib;
        }
        return Math.min(sidecarFreeMib, hostFreeMib);
    }

    public boolean deviceIs(String expected) {
        return expected != null && device != null && expected.equalsIgnoreCase(device);
    }
}