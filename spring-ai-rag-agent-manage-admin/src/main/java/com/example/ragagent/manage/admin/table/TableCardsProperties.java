package com.example.ragagent.manage.admin.table;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * A6/A7 表卡片配置（{@code app.table.cards.*}，**默认关**）。
 *
 * <p>关时：不读表、不调 embedding、不碰 Milvus、searchTables 返回空。开时：独立集合
 * {@code kb_table_cards}（与 kb_chunks* 完全隔离），建/载失败只 warning，检索回落 SQL 精确路。</p>
 */
@Component
@ConfigurationProperties(prefix = "app.table.cards")
public class TableCardsProperties {

    private boolean enabled = false;
    /** 卡片集合名（必须与共享集合不同；代码只操作本名，绝不 drop kb_chunks*）。 */
    private String collectionName = "kb_table_cards";
    /** 向量维数（与 embedding 模型一致）。 */
    private int dimension = 1024;
    /** 单卡文本上限。 */
    private int maxCardChars = 1600;
    /** 单卡最多列数。 */
    private int maxCardColumns = 40;
    /** 每列最多示例值数。 */
    private int maxSamplesPerColumn = 3;
    /** 示例值长度上限。 */
    private int maxSampleChars = 24;
    /** 标题长度上限。 */
    private int maxCaptionChars = 200;
    /** 批量 embedding 条数。 */
    private int embedBatchSize = 16;
    /** 默认 topK。 */
    private int searchTopK = 5;
    /** 候选倍数。 */
    private int searchCandidateFactor = 4;
    /** Milvus 失败时是否回落 SQL 精确检索。 */
    private boolean fallbackExact = true;
    /** 启动时是否对账（默认关，避免启动重嵌入）。 */
    private boolean reconcileOnStartup = false;
    /** 卡片模板版本（进 card_version）。 */
    private int templateVersion = 1;
    /** ensureReady 失败后的重试冷却（毫秒；失败不再永久禁用）。 */
    private long retryCooldownMs = 60_000L;

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }
    public String getCollectionName() { return collectionName; }
    public void setCollectionName(String collectionName) { this.collectionName = collectionName; }
    public int getDimension() { return dimension; }
    public void setDimension(int dimension) { this.dimension = dimension; }
    public int getMaxCardChars() { return maxCardChars; }
    public void setMaxCardChars(int maxCardChars) { this.maxCardChars = maxCardChars; }
    public int getMaxCardColumns() { return maxCardColumns; }
    public void setMaxCardColumns(int maxCardColumns) { this.maxCardColumns = maxCardColumns; }
    public int getMaxSamplesPerColumn() { return maxSamplesPerColumn; }
    public void setMaxSamplesPerColumn(int maxSamplesPerColumn) {
        this.maxSamplesPerColumn = maxSamplesPerColumn;
    }
    public int getMaxSampleChars() { return maxSampleChars; }
    public void setMaxSampleChars(int maxSampleChars) { this.maxSampleChars = maxSampleChars; }
    public int getMaxCaptionChars() { return maxCaptionChars; }
    public void setMaxCaptionChars(int maxCaptionChars) { this.maxCaptionChars = maxCaptionChars; }
    public int getEmbedBatchSize() { return embedBatchSize; }
    public void setEmbedBatchSize(int embedBatchSize) { this.embedBatchSize = embedBatchSize; }
    public int getSearchTopK() { return searchTopK; }
    public void setSearchTopK(int searchTopK) { this.searchTopK = searchTopK; }
    public int getSearchCandidateFactor() { return searchCandidateFactor; }
    public void setSearchCandidateFactor(int searchCandidateFactor) {
        this.searchCandidateFactor = searchCandidateFactor;
    }
    public boolean isFallbackExact() { return fallbackExact; }
    public void setFallbackExact(boolean fallbackExact) { this.fallbackExact = fallbackExact; }
    public boolean isReconcileOnStartup() { return reconcileOnStartup; }
    public void setReconcileOnStartup(boolean reconcileOnStartup) {
        this.reconcileOnStartup = reconcileOnStartup;
    }
    public int getTemplateVersion() { return templateVersion; }
    public void setTemplateVersion(int templateVersion) { this.templateVersion = templateVersion; }
    public long getRetryCooldownMs() { return retryCooldownMs; }
    public void setRetryCooldownMs(long retryCooldownMs) { this.retryCooldownMs = retryCooldownMs; }

    /**
     * 共享向量集合名守卫（P1）：卡片集合**绝不能**指向段落集合。
     * 空名、`kb_chunks`、`kb_chunks_v2` 以及任何 `kb_chunks*` 前缀均视为保留名。
     */
    public static boolean isReservedCollectionName(String name) {
        if (name == null || name.isBlank()) {
            return true;
        }
        String normalized = name.strip().toLowerCase(java.util.Locale.ROOT);
        return normalized.startsWith("kb_chunks");
    }
}