package com.example.ragagent.manage.admin.gpu;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * P1.2-S41 显卡自动开关化配置（{@code app.gpu.*}）。
 *
 * <p><b>默认开 = 探测与准入默认开</b>；不等于在线 rerank 默认开
 * （{@code app.retrieval.rerank.enabled} 仍为 false）。6GB 卡实测
 * embedding 3108 MiB + GPU rerank 3108 MiB = 6216 MiB &gt; 可用 4858 MiB，
 * 在线问答链路无法与 GPU rerank 共存，详见 docs/s41-gpu-switch.md。</p>
 *
 * <p><b>一键回滚</b>：{@code GPU_ENABLED=false}（或 yml 一行）→ 仲裁器完全放行、
 * 不探测、不告警，行为与 S41 之前逐字一致。</p>
 */
@ConfigurationProperties(prefix = "app.gpu")
public class GpuProperties {

    /** 总开关；false = 探测/仲裁/拒绝全部关闭（回滚语义）。 */
    private boolean enabled = true;

    /** 宿主 nvidia-smi 探测超时（毫秒）。 */
    private int hostProbeTimeoutMs = 1000;

    /** sidecar /health 超时（毫秒）；本机往返实测 47–53 ms，800 ms 已很宽松。 */
    private int healthTimeoutMs = 800;

    /** 探测结果缓存（毫秒）：后台刷新节流，请求路径只读内存快照。 */
    private long probeCacheMs = 30_000L;

    /**
     * <b>装载前</b>准入阈值（MiB）：模型尚未常驻时要求的最小空闲显存。
     * 3400 = 装载前 rerank 需求 3108 + 约 9.4% 余量；embedding 常驻时整卡 used 约 3108
     * （增量实测 ~1278，见 docs/s41-baseline.md 与 S39 三采样），故在线 rerank 必然被拒。
     *
     * <p>模型装载后<b>不再使用该值</b>（否则装载后 free 恒低于它，会永久拒绝），
     * 改用 {@link #postLoadMinFreeVramMib}。</p>
     */
    private int minFreeVramMib = 3400;

    /**
     * <b>装载后</b>安全下限（MiB）：模型已常驻时只防系统/其它进程被挤到 OOM。
     * 默认 800；不含任何性能余量语义，不要拿它当“装载前阈值”用。
     */
    private int postLoadMinFreeVramMib = 800;

    /** sidecar 必须自报该设备才允许走 GPU rerank。 */
    private String requireSidecarDevice = "cuda";

    /** 显存不足时是否允许驱逐 Ollama embedding（keep_alive=0）；默认关，只供离线批处理。 */
    private boolean evictEmbeddingOnPressure = false;

    /**
     * 驱逐 embedding 后的重新预热预算（毫秒）；仅驱逐开关打开时使用。
     *
     * <p>2026-12-22 真机实测：清空 `api/ps` 后同题首字 4083 ms vs 热态 573 ms → 重预热 ≈3510 ms；
     * 跨轮再测 4417 vs 430 → ≈3990 ms。取 5000 = 4.0 s + 25% 余量（此前估 10 s 高估 2.5–2.8 倍）。</p>
     */
    private int embeddingRewarmMs = 5_000;

    /**
     * 看门狗抽样间隔（请求数）。20 = 有卡时约每 20 次问答触发一次后台刷新尝试；
     * 配合 {@link #probeCacheMs} 30s 去重，实际探测频次 ≤ 2 次/分钟，
     * 开销留在后台线程，不占请求线程，也不高频打扰显卡驱动。
     */
    private int watchdogSampleEvery = 20;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public int getHostProbeTimeoutMs() {
        return hostProbeTimeoutMs;
    }

    public void setHostProbeTimeoutMs(int hostProbeTimeoutMs) {
        this.hostProbeTimeoutMs = hostProbeTimeoutMs;
    }

    public int getHealthTimeoutMs() {
        return healthTimeoutMs;
    }

    public void setHealthTimeoutMs(int healthTimeoutMs) {
        this.healthTimeoutMs = healthTimeoutMs;
    }

    public long getProbeCacheMs() {
        return probeCacheMs;
    }

    public void setProbeCacheMs(long probeCacheMs) {
        this.probeCacheMs = probeCacheMs;
    }

    public int getMinFreeVramMib() {
        return minFreeVramMib;
    }

    public void setMinFreeVramMib(int minFreeVramMib) {
        this.minFreeVramMib = minFreeVramMib;
    }

    public int getPostLoadMinFreeVramMib() {
        return postLoadMinFreeVramMib;
    }

    public void setPostLoadMinFreeVramMib(int postLoadMinFreeVramMib) {
        this.postLoadMinFreeVramMib = postLoadMinFreeVramMib;
    }

    public String getRequireSidecarDevice() {
        return requireSidecarDevice;
    }

    public void setRequireSidecarDevice(String requireSidecarDevice) {
        this.requireSidecarDevice = requireSidecarDevice;
    }

    public boolean isEvictEmbeddingOnPressure() {
        return evictEmbeddingOnPressure;
    }

    public void setEvictEmbeddingOnPressure(boolean evictEmbeddingOnPressure) {
        this.evictEmbeddingOnPressure = evictEmbeddingOnPressure;
    }

    public int getEmbeddingRewarmMs() {
        return embeddingRewarmMs;
    }

    public void setEmbeddingRewarmMs(int embeddingRewarmMs) {
        this.embeddingRewarmMs = embeddingRewarmMs;
    }

    public int getWatchdogSampleEvery() {
        return watchdogSampleEvery;
    }

    public void setWatchdogSampleEvery(int watchdogSampleEvery) {
        this.watchdogSampleEvery = watchdogSampleEvery;
    }
}