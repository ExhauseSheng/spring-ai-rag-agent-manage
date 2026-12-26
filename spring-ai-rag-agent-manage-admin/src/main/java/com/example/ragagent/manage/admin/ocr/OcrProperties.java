package com.example.ragagent.manage.admin.ocr;

import java.util.LinkedHashSet;
import java.util.Set;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * OCR 配置（{@code app.ocr.*}；3-B 起只剩引擎四态与远程/fake 参数）。
 *
 * <p>本地侧车/python/GPU 相关键（port/python-path/cuDNN/租约/显存/PID/健康等待）已随
 * 3-B 删除；OCR 不再占本地显存。</p>
 */
@ConfigurationProperties(prefix = "app.ocr")
public class OcrProperties {

    /** remote+空端点的启动失败文案（配置/引擎/启动校验共用，测试按它断言）。 */
    public static final String MISSING_ENDPOINT_MESSAGE =
            "OCR remote 模式必须配置 app.ocr.endpoint（当前为空）";

    /** vision 是主线（下一批接入）；本批只预留枚举值并 fail-fast。 */
    public static final String VISION_NOT_READY_MESSAGE =
            "OCR vision 适配器未接入（app.ocr.mode=vision）；本批请用 remote 或 fake";

    /**
     * 引擎模式（配置唯一入口）：
     * {@code VISION}=视觉大模型主线（默认，适配器未接入 ⇒ 启动失败）；
     * {@code REMOTE}=企业内网 HTTP OCR；{@code FAKE}=本地内置（零 GPU/零联网）；
     * {@code OFF}=运维关停 OCR（扫描件上传 400「OCR 未启用」，启动不探活）。
     */
    public enum Mode {
        VISION,
        REMOTE,
        FAKE,
        OFF
    }

    /**
     * 引擎模式：默认 {@code vision}（主线目标；适配器未接入 ⇒ 启动失败，绝不悄悄降级 fake）。
     * 企业端点用 {@code remote}（必须配 endpoint），本地调试用 {@code fake}。
     */
    private Mode mode = Mode.VISION;

    /** OCR 服务基址（remote 必填；请求打 {@code endpoint + "/ocr"}，探活打 {@code + "/health"}）。 */
    private String endpoint = "";

    /** 远程服务鉴权（可空；非空时带 {@code Authorization: Bearer}，绝不落日志）。 */
    private String apiKey = "";

    /** remote 启动探活失败时：true=启动失败（默认），false=WARN 后继续。 */
    private boolean healthRequired = true;

    /** fake 专用配置（仅本地/测试）。 */
    private Fake fake = new Fake();

    /**
     * 重启接管窗口：启动时把该时长内的 PENDING 重新投递（更旧的留给 30min 清扫）。
     * 3-B 保留：它是队列语义，不是显存/租约语义。
     */
    private long pendingTimeoutMs = 300_000L;

    /** 页级尝试次数（含首次）。 */
    private int pageRetries = 3;

    /** 单页 OCR 请求超时（远端 remote 的 HTTP timeout）。 */
    private int pageTimeoutMs = 30_000;

    /**
     * mode 是唯一入口。{@link Mode#OFF} 保留运维一键关停能力（扫描件上传 400），
     * 其余三态均算启用。
     */
    public boolean isEnabled() { return mode != null && mode != Mode.OFF; }

    public Mode getMode() { return mode; }
    public void setMode(Mode mode) { this.mode = mode == null ? Mode.VISION : mode; }
    public String getEndpoint() { return endpoint; }
    public void setEndpoint(String endpoint) { this.endpoint = endpoint; }
    public String getApiKey() { return apiKey; }
    public void setApiKey(String apiKey) { this.apiKey = apiKey; }
    public boolean isHealthRequired() { return healthRequired; }
    public void setHealthRequired(boolean healthRequired) { this.healthRequired = healthRequired; }
    public Fake getFake() { return fake; }
    public void setFake(Fake fake) { this.fake = fake == null ? new Fake() : fake; }
    public long getPendingTimeoutMs() { return pendingTimeoutMs; }
    public void setPendingTimeoutMs(long pendingTimeoutMs) { this.pendingTimeoutMs = pendingTimeoutMs; }
    public int getPageRetries() { return pageRetries; }
    public void setPageRetries(int pageRetries) { this.pageRetries = pageRetries; }
    public int getPageTimeoutMs() { return pageTimeoutMs; }
    public void setPageTimeoutMs(int pageTimeoutMs) { this.pageTimeoutMs = pageTimeoutMs; }

    /**
     * fake 引擎配置（仅本地/测试）：{@code app.ocr.fake.fail-pages=3,7}。
     *
     * <p>用于验证页级重试与断点续跑；默认空 = 不注入故障。fake 恒零网络/零端口。</p>
     */
    public static class Fake {

        private Set<Integer> failPages = new LinkedHashSet<>();

        public Set<Integer> getFailPages() { return failPages; }

        public void setFailPages(Set<Integer> failPages) {
            this.failPages = failPages == null
                    ? new LinkedHashSet<>() : new LinkedHashSet<>(failPages);
        }
    }
}