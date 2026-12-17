package com.example.ragagent.manage.admin.chat;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 问答 token 计价配置（app.qa.pricing.*；P1.1 G11b）。
 *
 * <p>单价来自 DeepSeek 官方价（2026-12-17）：<code>deepseek-flash</code> per 1M tokens
 * 谷时 input miss $0.15 / input hit $0.003 / output $0.6；峰时 = ×2。
 * 峰时定义：UTC 周一至周五 01:00–04:00 与 06:00–10:00，其余（含周末全天）为谷时。</p>
 */
@Component
@ConfigurationProperties(prefix = "app.qa.pricing")
public class QaPricingProperties {

    /** 输入 cache miss 单价（USD / 1M tokens，谷时）。 */
    private double inputMissUsdPerMillion = 0.15;
    /** 输入 cache hit 单价（USD / 1M tokens，谷时）。 */
    private double inputHitUsdPerMillion = 0.003;
    /** 输出单价（USD / 1M tokens，谷时）。 */
    private double outputUsdPerMillion = 0.6;
    /** 峰时倍率（峰时 = 谷时 × 该倍率）。 */
    private double peakMultiplier = 2.0;
    /** 记录 model 缺失时的兜底模型名。 */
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