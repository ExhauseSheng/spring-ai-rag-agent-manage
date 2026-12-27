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
    public IntentLlm getIntentLlm() { return intentLlm; }
}