package com.example.ragagent.manage.admin.eval.entity;

import java.time.LocalDateTime;

import com.baomidou.mybatisplus.annotation.FieldStrategy;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

/** 问答答案反馈（V10 qa_feedback；G8c）。 */
@TableName("qa_feedback")
public class QaFeedback {

    @TableId(type = IdType.ASSIGN_ID)
    private Long id;
    private Long traceId;
    private String sessionId;
    private Long userId;
    private String feedbackKey;
    private String clientKey;
    private String rating;
    /**
     * S24 P1-2：改判时必须能把旧值清空（如 👎+原因 → 👍 无原因）。
     * MP 默认 NOT_NULL 会跳过 null 列，故显式 ALWAYS；只作用于 reason/comment，
     * trace_id/client_key 等回填列不受影响。
     */
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private String reason;
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private String comment;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public Long getTraceId() { return traceId; }
    public void setTraceId(Long traceId) { this.traceId = traceId; }
    public String getSessionId() { return sessionId; }
    public void setSessionId(String sessionId) { this.sessionId = sessionId; }
    public Long getUserId() { return userId; }
    public void setUserId(Long userId) { this.userId = userId; }
    public String getFeedbackKey() { return feedbackKey; }
    public void setFeedbackKey(String feedbackKey) { this.feedbackKey = feedbackKey; }
    public String getClientKey() { return clientKey; }
    public void setClientKey(String clientKey) { this.clientKey = clientKey; }
    public String getRating() { return rating; }
    public void setRating(String rating) { this.rating = rating; }
    public String getReason() { return reason; }
    public void setReason(String reason) { this.reason = reason; }
    public String getComment() { return comment; }
    public void setComment(String comment) { this.comment = comment; }
    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
    public LocalDateTime getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(LocalDateTime updatedAt) { this.updatedAt = updatedAt; }
}