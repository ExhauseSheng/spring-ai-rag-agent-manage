package com.example.ragagent.manage.admin.table;

import java.util.List;
import java.util.Locale;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * A5 列字典配置（{@code app.table.column-dictionary.*}）。
 *
 * <p>LLM 兜底**默认关**：只在规则判定后仍 {@code needs_review} 时、按表头 + 3 个脱敏样例调用，
 * 不发 kb_id/文件名/caption/行号；失败/超时保持 NEEDS_REVIEW。默认关时不发起任何网络请求。</p>
 */
@Component
@ConfigurationProperties(prefix = "app.table.column-dictionary")
public class TableDictionaryProperties {

    /** 种子词典 classpath 位置。 */
    private String seed = "classpath:table/column-dictionary.tsv";
    /** 类型推断样本数（前 N 个非空数据单元格）。 */
    private int typeSampleSize = 50;
    /** 类型主占比阈值。 */
    private double typeRatio = 0.8;
    /** 分组列 cardinality 上限。 */
    private double groupCardinalityMax = 0.20;
    /** 分组列置信度下限（低于不选）。 */
    private double groupConfidenceMin = 0.5;
    /** 列置信度低于该值 → NEEDS_REVIEW。 */
    private double reviewConfidence = 0.6;

    private final Llm llm = new Llm();

    /** LLM 兜底配置。 */
    public static class Llm {
        private boolean enabled = false;
        private int timeoutMs = 2000;
        private int maxColumnsPerRequest = 20;
        private int maxSampleChars = 32;
        private String baseUrl = "https://api.deepseek.com";
        private String model = "deepseek-chat";
        private String apiKey = "";
        private int cacheSize = 1000;

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
        public int getTimeoutMs() { return timeoutMs; }
        public void setTimeoutMs(int timeoutMs) { this.timeoutMs = timeoutMs; }
        public int getMaxColumnsPerRequest() { return maxColumnsPerRequest; }
        public void setMaxColumnsPerRequest(int maxColumnsPerRequest) {
            this.maxColumnsPerRequest = maxColumnsPerRequest;
        }
        public int getMaxSampleChars() { return maxSampleChars; }
        public void setMaxSampleChars(int maxSampleChars) {
            this.maxSampleChars = maxSampleChars;
        }
        public String getBaseUrl() { return baseUrl; }
        public void setBaseUrl(String baseUrl) { this.baseUrl = baseUrl; }
        public String getModel() { return model; }
        public void setModel(String model) { this.model = model; }
        public String getApiKey() { return apiKey; }
        public void setApiKey(String apiKey) { this.apiKey = apiKey; }
        public int getCacheSize() { return cacheSize; }
        public void setCacheSize(int cacheSize) { this.cacheSize = cacheSize; }
    }

    public String getSeed() { return seed; }
    public void setSeed(String seed) { this.seed = seed; }
    public int getTypeSampleSize() { return typeSampleSize; }
    public void setTypeSampleSize(int typeSampleSize) { this.typeSampleSize = typeSampleSize; }
    public double getTypeRatio() { return typeRatio; }
    public void setTypeRatio(double typeRatio) { this.typeRatio = typeRatio; }
    public double getGroupCardinalityMax() { return groupCardinalityMax; }
    public void setGroupCardinalityMax(double groupCardinalityMax) {
        this.groupCardinalityMax = groupCardinalityMax;
    }
    public double getGroupConfidenceMin() { return groupConfidenceMin; }
    public void setGroupConfidenceMin(double groupConfidenceMin) {
        this.groupConfidenceMin = groupConfidenceMin;
    }
    public double getReviewConfidence() { return reviewConfidence; }
    public void setReviewConfidence(double reviewConfidence) {
        this.reviewConfidence = reviewConfidence;
    }
    public Llm getLlm() { return llm; }

    /** 归一化：NFKC → 去控制字符/BOM → 小写 → 去单位/括号 → 空白压缩 → 截断。 */
    public static String normalize(String raw) {
        if (raw == null) {
            return "";
        }
        String text = java.text.Normalizer.normalize(raw, java.text.Normalizer.Form.NFKC);
        text = text.replace("\uFEFF", "")
                .replaceAll("[\\p{Cntrl}]", " ")
                .toLowerCase(Locale.ROOT);
        // 单位后缀（元/万元/%）整体丢弃；其余括号只去符号、保留内容（「客户名称（全称）」→「客户名称 全称」）
        text = text.replaceAll("\\s*[（(]\\s*(元|万元|%|％)\\s*[）)]\\s*$", " ");
        text = text.replaceAll("[*＊]", " ");
        text = text.replaceAll("[（(\\[\\]）)]", " ");
        text = text.replaceAll("[_\\-/]+", " ");
        text = text.replaceAll("\\s+", " ").strip();
        return text.length() <= 128 ? text : text.substring(0, 128);
    }
}