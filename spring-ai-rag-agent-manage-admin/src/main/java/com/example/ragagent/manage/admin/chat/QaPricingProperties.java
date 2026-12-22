package com.example.ragagent.manage.admin.chat;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 问答 token 计价配置（app.qa.pricing.*；P1.1 G11b）。
 *
 * <p><b>默认 DeepSeek 官方口径</b>（S47 起默认厂商回退 DeepSeek）：谷时 input miss 0.15、
 * hit 0.003、output 0.6 USD/1M，峰时 ×2。</p>
 *
 * <p><b>切到千帆时</b>需同步覆盖这 5 项（千帆口径：input-miss/input-hit 0.1389、
 * output 0.5556、peak-multiplier 1.0、default-model deepseek-v4.1-flash-1214）：
 * 即输入 1 元/百万、输出 4 元/百万人民币，按 7.2 折算 USD；千帆无缓存价、无峰谷价；
 * Token 套餐覆盖期边际成本为 0，这里仍按目录价记账便于横向比较。</p>
 */
@Component
@ConfigurationProperties(prefix = "app.qa.pricing")
public class QaPricingProperties {

    /** 输入 cache miss 单价（USD / 1M tokens）。DeepSeek 官方谷时价。 */
    private double inputMissUsdPerMillion = 0.15;
    /** 输入 cache hit 单价（USD / 1M tokens）。DeepSeek 官方谷时价。 */
    private double inputHitUsdPerMillion = 0.003;
    /** 输出单价（USD / 1M tokens）。DeepSeek 官方谷时价。 */
    private double outputUsdPerMillion = 0.6;
    /** 峰时倍率。DeepSeek 官方峰时 ×2；千帆无峰谷价时覆盖为 1.0。 */
    private double peakMultiplier = 2.0;
    /** 记录 model 缺失时的兜底模型名（切千帆时覆盖为 deepseek-v4.1-flash-1214）。 */
    private String defaultModel = "deepseek-chat";

    public double getInputMissUsdPerMillion() { return inputMissUsdPerMillion; }
    public void setInputMissUsdPerMillion(double v) { this.inputMissUsdPerMillion = v; }
    public double getInputHitUsdPerMillion() { return inputHitUsdPerMillion; }
    public void setInputHitUsdPerMillion(double v) { this.inputHitUsdPerMillion = v; }
    public double getOutputUsdPerMillion() { return outputUsdPerMillion; }
    public void setOutputUsdPerMillion(double v) { this.outputUsdPerMillion = v; }
    public double getPeakMultiplier() { return peakMultiplier; }
    public void setPeakMultiplier(double v) { this.peakMultiplier = v; }
    public String getDefaultModel() { return defaultModel; }
    public void setDefaultModel(String v) { this.defaultModel = v; }
}