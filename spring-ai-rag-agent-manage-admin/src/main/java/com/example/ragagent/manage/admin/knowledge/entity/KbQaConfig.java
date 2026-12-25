package com.example.ragagent.manage.admin.knowledge.entity;

import java.math.BigDecimal;
import java.time.LocalDateTime;

import com.baomidou.mybatisplus.annotation.FieldStrategy;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

/**
 * 知识库问答配置（V4__m3_qa_config.sql；功能设计 4.5 五项配置，每库一行）。
 * 拒答开关 P0 强制开（已拍板决策 2），仅可读、接口层拒绝写 false。
 */
@TableName("kb_qa_config")
public class KbQaConfig {

    /** 主键即 kb_id（每库至多一行）。 */
    @TableId(type = IdType.INPUT)
    private Long kbId;
    private String systemPrompt;
    /** 召回条数 1~20 */
    private Integer topN;
    /** 相似度阈值 0~1，两位小数（召回测试同源使用） */
    private BigDecimal similarityThreshold;
    /** 引用溯源开关：1=开（默认），0=关 */
    private Integer citationEnabled;
    /** 拒答开关：恒为 1（P0 强制开） */
    private Integer refusalEnabled;
    /** 检索方式（V13）：NULL=跟随全局 app.retrieval.mode；vector / hybrid。 */
    @TableField(updateStrategy = FieldStrategy.ALWAYS) // 允许“恢复跟随全局”把值清成 NULL
    private String retrievalMode;
    /** 精排开关（V13）：NULL=跟随全局 app.retrieval.rerank.enabled；1=开 0=关。 */
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private Integer rerankEnabled;
    /** Query 改写开关（V15）：NULL=跟随全局 app.retrieval.query-rewrite.enabled；1=开 0=关。 */
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private Integer queryRewriteEnabled;
    private Long updatedBy;
    private LocalDateTime updatedAt;

    public Long getKbId() { return kbId; }
    public void setKbId(Long kbId) { this.kbId = kbId; }
    public String getSystemPrompt() { return systemPrompt; }
    public void setSystemPrompt(String systemPrompt) { this.systemPrompt = systemPrompt; }
    public Integer getTopN() { return topN; }
    public void setTopN(Integer topN) { this.topN = topN; }
    public BigDecimal getSimilarityThreshold() { return similarityThreshold; }
    public void setSimilarityThreshold(BigDecimal similarityThreshold) { this.similarityThreshold = similarityThreshold; }
    public Integer getCitationEnabled() { return citationEnabled; }
    public void setCitationEnabled(Integer citationEnabled) { this.citationEnabled = citationEnabled; }
    public Integer getRefusalEnabled() { return refusalEnabled; }
    public void setRefusalEnabled(Integer refusalEnabled) { this.refusalEnabled = refusalEnabled; }
    public String getRetrievalMode() { return retrievalMode; }
    public void setRetrievalMode(String retrievalMode) { this.retrievalMode = retrievalMode; }
    public Integer getRerankEnabled() { return rerankEnabled; }
    public void setRerankEnabled(Integer rerankEnabled) { this.rerankEnabled = rerankEnabled; }
    public Integer getQueryRewriteEnabled() { return queryRewriteEnabled; }
    public void setQueryRewriteEnabled(Integer queryRewriteEnabled) { this.queryRewriteEnabled = queryRewriteEnabled; }
    public Long getUpdatedBy() { return updatedBy; }
    public void setUpdatedBy(Long updatedBy) { this.updatedBy = updatedBy; }
    public LocalDateTime getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(LocalDateTime updatedAt) { this.updatedAt = updatedAt; }
}
