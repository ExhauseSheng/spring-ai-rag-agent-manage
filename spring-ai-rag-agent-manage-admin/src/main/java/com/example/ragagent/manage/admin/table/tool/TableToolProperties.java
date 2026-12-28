package com.example.ragagent.manage.admin.table.tool;

import java.util.ArrayList;
import java.util.List;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * B 批工具底座配置（{@code app.tool-agent.*}，**默认关**）。
 *
 * <p>关闭时：不读表、不调 embedding、不查 SQL、不调 Stage1；ToolRegistry 仍可列出 schema
 * （供 B2 构造 tool callbacks），但 Dispatcher 一律 {@code TOOL_DISABLED}。</p>
 */
@Component
@ConfigurationProperties(prefix = "app.tool-agent")
public class TableToolProperties {

    private boolean enabled = false;
    /** kb 白名单；空 = fail-closed（任何 kb 都不允许工具）。 */
    private List<Long> kbAllowlist = new ArrayList<>();
    /** search_kb 独立开关（默认关；关时不注册该工具）。 */
    private boolean searchKbEnabled = false;
    /** S2：schema 档位 full|compact（默认 compact；full+两轮 = B6 等价）。 */
    private String schemaProfile = "compact";
    /** S2：单轮主路径（候选注入；默认 true；false = B6 两轮）。 */
    private boolean singleRound = true;
    /** S2：单轮前置发现（服务端本地 discover，无 LLM token；默认 true）。 */
    private boolean preDiscover = true;
    /** S2：Stage1 思考模式（默认 false = DeepSeek disableThinking；true 回退 B6 thinking）。 */
    private boolean stage1Thinking = false;
    /** S2 L3：按意图注册工具子集（实验，默认关）。 */
    private boolean subsetByIntent = false;
    /** S2：Stage2 数据块字符上限（默认 12k，A/B 通过前不动）。 */
    private int stage2MaxChars = 12_000;
    /** S2：单轮 Stage1 maxTokens（设计 §4.2 建议 160）。 */
    private int stage1SingleRoundMaxTokens = 160;
    /** S2.3：动作结果非空必须作答；false = Stage2 原文回滚（B6 逐字节）。 */
    private boolean stage2NonRefusal = true;
    private int maxCalls = 4;
    private int stage1MaxRounds = 2;
    private long maxTotalMs = 8_000L;
    private long perCallMs = 1_500L;
    private int maxRows = 50;
    private int maxCells = 2_000;
    private int maxResultChars = 12_000;
    private int maxGroupBy = 2;
    private int maxDistinct = 200;
    private int stage1MaxTokens = 300;
    private double probeThreshold = 0.45;
    private boolean fallbackOnUncertain = true;

    private final IntentLlm intentLlm = new IntentLlm();

    public static class IntentLlm {
        private boolean enabled = false;
        private int maxCalls = 1;
        private long timeoutMs = 1_500L;
        private int maxTables = 5;

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
        public int getMaxCalls() { return maxCalls; }
        public void setMaxCalls(int maxCalls) { this.maxCalls = maxCalls; }
        public long getTimeoutMs() { return timeoutMs; }
        public void setTimeoutMs(long timeoutMs) { this.timeoutMs = timeoutMs; }
        public int getMaxTables() { return maxTables; }
        public void setMaxTables(int maxTables) { this.maxTables = maxTables; }
    }

    /** 当前 kb 是否被允许使用工具（空白名单 = fail-closed）。 */
    public boolean allowsKb(Long kbId) {
        return kbId != null && kbAllowlist != null && kbAllowlist.contains(kbId);
    }

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }
    public List<Long> getKbAllowlist() { return kbAllowlist; }
    public void setKbAllowlist(List<Long> kbAllowlist) {
        this.kbAllowlist = kbAllowlist == null ? new ArrayList<>() : kbAllowlist;
    }
    public boolean isSearchKbEnabled() { return searchKbEnabled; }
    public void setSearchKbEnabled(boolean searchKbEnabled) {
        this.searchKbEnabled = searchKbEnabled;
    }
    public int getMaxCalls() { return maxCalls; }
    public void setMaxCalls(int maxCalls) { this.maxCalls = maxCalls; }
    public int getStage1MaxRounds() { return stage1MaxRounds; }
    public void setStage1MaxRounds(int stage1MaxRounds) {
        this.stage1MaxRounds = stage1MaxRounds;
    }
    public long getMaxTotalMs() { return maxTotalMs; }
    public void setMaxTotalMs(long maxTotalMs) { this.maxTotalMs = maxTotalMs; }
    public long getPerCallMs() { return perCallMs; }
    public void setPerCallMs(long perCallMs) { this.perCallMs = perCallMs; }
    public int getMaxRows() { return maxRows; }
    public void setMaxRows(int maxRows) { this.maxRows = maxRows; }
    public int getMaxCells() { return maxCells; }
    public void setMaxCells(int maxCells) { this.maxCells = maxCells; }
    public int getMaxResultChars() { return maxResultChars; }
    public void setMaxResultChars(int maxResultChars) {
        this.maxResultChars = maxResultChars;
    }
    public int getMaxGroupBy() { return maxGroupBy; }
    public void setMaxGroupBy(int maxGroupBy) { this.maxGroupBy = maxGroupBy; }
    public int getMaxDistinct() { return maxDistinct; }
    public void setMaxDistinct(int maxDistinct) { this.maxDistinct = maxDistinct; }
    public int getStage1MaxTokens() { return stage1MaxTokens; }
    public void setStage1MaxTokens(int stage1MaxTokens) {
        this.stage1MaxTokens = stage1MaxTokens;
    }
    public double getProbeThreshold() { return probeThreshold; }
    public void setProbeThreshold(double probeThreshold) {
        this.probeThreshold = probeThreshold;
    }
    public boolean isFallbackOnUncertain() { return fallbackOnUncertain; }
    public void setFallbackOnUncertain(boolean fallbackOnUncertain) {
        this.fallbackOnUncertain = fallbackOnUncertain;
    }
    public String getSchemaProfile() { return schemaProfile; }
    public void setSchemaProfile(String schemaProfile) {
        this.schemaProfile = schemaProfile;
    }
    public boolean isSingleRound() { return singleRound; }
    public void setSingleRound(boolean singleRound) { this.singleRound = singleRound; }
    public boolean isPreDiscover() { return preDiscover; }
    public void setPreDiscover(boolean preDiscover) { this.preDiscover = preDiscover; }
    public boolean isStage1Thinking() { return stage1Thinking; }
    public void setStage1Thinking(boolean stage1Thinking) {
        this.stage1Thinking = stage1Thinking;
    }
    public boolean isSubsetByIntent() { return subsetByIntent; }
    public void setSubsetByIntent(boolean subsetByIntent) {
        this.subsetByIntent = subsetByIntent;
    }
    public int getStage2MaxChars() { return stage2MaxChars; }
    public void setStage2MaxChars(int stage2MaxChars) { this.stage2MaxChars = stage2MaxChars; }
    public int getStage1SingleRoundMaxTokens() { return stage1SingleRoundMaxTokens; }
    public void setStage1SingleRoundMaxTokens(int value) {
        this.stage1SingleRoundMaxTokens = value;
    }
    public boolean isStage2NonRefusal() { return stage2NonRefusal; }
    public void setStage2NonRefusal(boolean stage2NonRefusal) {
        this.stage2NonRefusal = stage2NonRefusal;
    }
    public IntentLlm getIntentLlm() { return intentLlm; }
}