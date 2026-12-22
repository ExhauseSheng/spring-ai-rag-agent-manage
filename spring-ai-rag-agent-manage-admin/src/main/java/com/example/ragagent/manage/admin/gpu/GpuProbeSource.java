package com.example.ragagent.manage.admin.gpu;

/**
 * 显卡探测的数据源抽象（P1.2-S41）。
 *
 * <p>请求路径只调用 {@link #snapshot()}（读 volatile 内存快照，微秒级）；
 * 真正会发 HTTP / 起进程的探测只在后台线程或抽样点通过 {@link #refreshAsync()} 触发。
 * 抽出接口是为了让仲裁逻辑可在不起 Spring / 不起 sidecar 的单测里验证。</p>
 */
public interface GpuProbeSource {

    /** 最近一次探测快照；从未探测时为 {@link GpuSnapshot#unknown()}。 */
    GpuSnapshot snapshot();

    /** 异步刷新（受 probe-cache-ms 节流、去重）；绝不阻塞调用方。 */
    void refreshAsync();

    /**
     * 同步刷新并返回新快照（仅供后台 worker / 单测；请求路径禁止调用）。
     *
     * <p>S39：驱逐 embedding 后必须立刻重探 free 再判，不能吃 30s 旧缓存。
     * 默认实现返回当前快照，兼容既有测试桩。</p>
     */
    default GpuSnapshot refreshNow() {
        return snapshot();
    }
}