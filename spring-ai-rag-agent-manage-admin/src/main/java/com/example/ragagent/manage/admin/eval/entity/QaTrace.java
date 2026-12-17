package com.example.ragagent.manage.admin.eval.entity;

import java.time.LocalDateTime;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

/** 检索 trace（V8 qa_trace；G11a）。 */
@TableName("qa_trace")
public class QaTrace {

    @TableId(type = IdType.ASSIGN_ID)
    private Long id;
    private String sessionId;
    private Long kbId;
    private Long userId;
    private String question;
    private String effectiveQuery;
    private String retrievalMode;
    private Integer rerankApplied;
    private Integer hitCount;
    private Double top1Score;
    private String hitsJson;
    private Integer recallMs;
    private Integer rerankMs;
    private LocalDateTime createdAt;
    private Long usageId;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public String getSessionId() { return sessionId; }
    public void setSessionId(String sessionId) { this.sessionId = sessionId; }
    public Long getKbId() { return kbId; }
    public void setKbId(Long kbId) { this.kbId = kbId; }
    public Long getUserId() { return userId; }
    public void setUserId(Long userId) { this.userId = userId; }
    public String getQuestion() { return question; }
    public void setQuestion(String question) { this.question = question; }
    public String getEffectiveQuery() { return effectiveQuery; }
    public void setEffectiveQuery(String effectiveQuery) { this.effectiveQuery = effectiveQuery; }
    public String getRetrievalMode() { return retrievalMode; }
    public void setRetrievalMode(String retrievalMode) { this.retrievalMode = retrievalMode; }
    public Integer getRerankApplied() { return rerankApplied; }
    public void setRerankApplied(Integer rerankApplied) { this.rerankApplied = rerankApplied; }
    public Integer getHitCount() { return hitCount; }
    public void setHitCount(Integer hitCount) { this.hitCount = hitCount; }
    public Double getTop1Score() { return top1Score; }
    public void setTop1Score(Double top1Score) { this.top1Score = top1Score; }
    public String getHitsJson() { return hitsJson; }
    public void setHitsJson(String hitsJson) { this.hitsJson = hitsJson; }
    public Integer getRecallMs() { return recallMs; }
    public void setRecallMs(Integer recallMs) { this.recallMs = recallMs; }
    public Integer getRerankMs() { return rerankMs; }
    public void setRerankMs(Integer rerankMs) { this.rerankMs = rerankMs; }
    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
    public Long getUsageId() { return usageId; }
    public void setUsageId(Long usageId) { this.usageId = usageId; }
}