package com.example.ragagent.manage.admin.ocr;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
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

    /** vision（OpenAI 兼容视觉大模型）配置。 */
    private Vision vision = new Vision();

    /** 判定策略（文字层直取）配置。 */
    private Decision decision = new Decision();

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
    public Vision getVision() { return vision; }
    public void setVision(Vision vision) { this.vision = vision == null ? new Vision() : vision; }
    public Decision getDecision() { return decision; }
    public void setDecision(Decision decision) {
        this.decision = decision == null ? new Decision() : decision;
    }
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

    /**
     * 视觉大模型 OCR（OpenAI 兼容 {@code /chat/completions}）。
     *
     * <p>厂商/模型全部是配置项；代码里不出现任何厂商域名或模型名。{@code extra-body}
     * 原样透传厂商私有字段（部分厂商默认开思考、白烧 token，需显式关闭）。</p>
     */
    public static class Vision {

        /** 严格逐字转录提示（不改写/不润色/不总结/不补全/不翻译；表格 GFM；看不清写 ⌷；只输出正文）。 */
        public static final String DEFAULT_PROMPT =
                "你是严格的文档转录引擎。逐字转录图片中的全部可见文字：不改写、不润色、不总结、不补全、不翻译；"
                        + "保留原有行序与段落；表格用 Markdown 表格表示（行列一致）；看不清的字符写 ⌷；"
                        + "只输出正文，不要代码围栏或解释。";

        private String baseUrl = "";
        private String model = "";
        private String apiKey = "";
        /** 渲染 dpi：视觉链路默认 200（150 已够，上限 300；300 会把图 token 抬数倍）。 */
        private int dpi = 200;
        private int timeoutMs = 60_000;
        private double temperature = 0.0;
        private int maxTokens = 4096;
        private Map<String, Object> extraBody = new LinkedHashMap<>();
        private String prompt = DEFAULT_PROMPT;
        private Fidelity fidelity = new Fidelity();

        public String getBaseUrl() { return baseUrl; }
        public void setBaseUrl(String baseUrl) { this.baseUrl = baseUrl; }
        public String getModel() { return model; }
        public void setModel(String model) { this.model = model; }
        public String getApiKey() { return apiKey; }
        public void setApiKey(String apiKey) { this.apiKey = apiKey; }
        public int getDpi() { return dpi; }
        public void setDpi(int dpi) { this.dpi = dpi; }
        public int getTimeoutMs() { return timeoutMs; }
        public void setTimeoutMs(int timeoutMs) { this.timeoutMs = timeoutMs; }
        public double getTemperature() { return temperature; }
        public void setTemperature(double temperature) { this.temperature = temperature; }
        public int getMaxTokens() { return maxTokens; }
        public void setMaxTokens(int maxTokens) { this.maxTokens = maxTokens; }
        public Map<String, Object> getExtraBody() { return extraBody; }
        public void setExtraBody(Map<String, Object> extraBody) {
            this.extraBody = extraBody == null ? new LinkedHashMap<>() : new LinkedHashMap<>(extraBody);
        }
        public String getPrompt() { return prompt; }
        public void setPrompt(String prompt) {
            this.prompt = prompt == null || prompt.isBlank() ? DEFAULT_PROMPT : prompt;
        }
        public Fidelity getFidelity() { return fidelity; }
        public void setFidelity(Fidelity fidelity) {
            this.fidelity = fidelity == null ? new Fidelity() : fidelity;
        }
    }

    /** 页级保真阈值（全部可配；默认“标记不阻断”）。 */
    public static class Fidelity {

        /** 输出正文 < 该字符数 → EMPTY。 */
        private int emptyMinChars = 20;
        /** ⌷ 占位符占比上限；超过 → LOW_QUALITY。 */
        private double placeholderRatioMax = 0.05;
        /** 同一行连续重复次数 ≥ 该值 → REPEATED。 */
        private int repeatMin = 3;
        /** 数字召回下限（对照文本层）；低于 → NUMBER_MISSING。 */
        private double digitsRecallMin = 0.98;
        /** 输出/文本层长度比区间；超出 → LEN_SUSPECT。 */
        private double lenRatioMin = 0.7;
        private double lenRatioMax = 1.3;
        /** true = 有 needs-review 时阻断入库（默认 false：只标记）。 */
        private boolean blockOnReview = false;

        public int getEmptyMinChars() { return emptyMinChars; }
        public void setEmptyMinChars(int emptyMinChars) { this.emptyMinChars = emptyMinChars; }
        public double getPlaceholderRatioMax() { return placeholderRatioMax; }
        public void setPlaceholderRatioMax(double placeholderRatioMax) {
            this.placeholderRatioMax = placeholderRatioMax;
        }
        public int getRepeatMin() { return repeatMin; }
        public void setRepeatMin(int repeatMin) { this.repeatMin = repeatMin; }
        public double getDigitsRecallMin() { return digitsRecallMin; }
        public void setDigitsRecallMin(double digitsRecallMin) { this.digitsRecallMin = digitsRecallMin; }
        public double getLenRatioMin() { return lenRatioMin; }
        public void setLenRatioMin(double lenRatioMin) { this.lenRatioMin = lenRatioMin; }
        public double getLenRatioMax() { return lenRatioMax; }
        public void setLenRatioMax(double lenRatioMax) { this.lenRatioMax = lenRatioMax; }
        public boolean isBlockOnReview() { return blockOnReview; }
        public void setBlockOnReview(boolean blockOnReview) { this.blockOnReview = blockOnReview; }
    }

    /**
     * 判定策略（A1「文字层直取」）：决定哪些页可以不调云 OCR。
     *
     * <p>默认值 = 成本优先：{@code whole-document-ratio=1.0} 取消「扫描页 &gt;30% 就整档 OCR」，
     * 文字页不再白付云费用。回退旧行为只改这一行：{@code whole-document-ratio: 0.3}。</p>
     */
    public static class Decision {

        /**
         * 缺文本页占比 &gt; 该值时升级为整档 OCR（严格大于）。
         * 默认 1.0 ⇒ 永不升级（逐页最省）；0.3 ⇒ 旧行为。
         */
        private double wholeDocumentRatio = 1.0;

        /** NO_TEXT 下限：非空白字符数（与旧判定完全一致，零成本回归）。 */
        private int minContentChars = 50;

        /** NO_TEXT 强信号下限：字母+数字字符数（纯符号/页码/乱码页不可能是正文）。 */
        private int minAlnumChars = 20;

        /** 跨页重复页眉/页脚识别：至少在这么多页的页眉页脚区出现才算样板行。 */
        private int boilerplateMinPages = 3;

        /** 跨页重复页眉/页脚识别：还须覆盖总页数的该比例。 */
        private double boilerplateMinPageRatio = 0.5;

        /**
         * U+FFFD / PUA / 非法控制字符占比上限；超过 → NOISY_TEXT。
         *
         * <p>默认 10%：图标字体（Wingdings 项目符号/复选框）会给正常正文掺几个 PUA 字符，
         * 5% 会把这类页误送云 OCR；坏 CMap 的页 PUA 密度远超 10%，仍能识别。</p>
         */
        private double garbledRatioMax = 0.10;

        /**
         * 全档累计文字层字符上限（UTF-16 code unit）。常规 500 页书 ~1–2M，默认 20M 约 10× 余量。
         * {@code ≤0 = 不限制}（运维逃生）。超限 → 不 OCR，交既有解析链路。
         */
        private long maxTotalChars = 20_000_000L;

        /** 全档累计保留的页眉页脚 key 字符上限（约 2B/字符）；{@code ≤0 = 不限制}。 */
        private long maxZoneKeyChars = 4_000_000L;

        public double getWholeDocumentRatio() { return wholeDocumentRatio; }
        public void setWholeDocumentRatio(double wholeDocumentRatio) {
            this.wholeDocumentRatio = wholeDocumentRatio;
        }
        public int getMinContentChars() { return minContentChars; }
        public void setMinContentChars(int minContentChars) { this.minContentChars = minContentChars; }
        public int getMinAlnumChars() { return minAlnumChars; }
        public void setMinAlnumChars(int minAlnumChars) { this.minAlnumChars = minAlnumChars; }
        public int getBoilerplateMinPages() { return boilerplateMinPages; }
        public void setBoilerplateMinPages(int boilerplateMinPages) {
            this.boilerplateMinPages = boilerplateMinPages;
        }
        public double getBoilerplateMinPageRatio() { return boilerplateMinPageRatio; }
        public void setBoilerplateMinPageRatio(double boilerplateMinPageRatio) {
            this.boilerplateMinPageRatio = boilerplateMinPageRatio;
        }
        public double getGarbledRatioMax() { return garbledRatioMax; }
        public void setGarbledRatioMax(double garbledRatioMax) {
            this.garbledRatioMax = garbledRatioMax;
        }
        public long getMaxTotalChars() { return maxTotalChars; }
        public void setMaxTotalChars(long maxTotalChars) { this.maxTotalChars = maxTotalChars; }
        public long getMaxZoneKeyChars() { return maxZoneKeyChars; }
        public void setMaxZoneKeyChars(long maxZoneKeyChars) {
            this.maxZoneKeyChars = maxZoneKeyChars;
        }
    }
}
