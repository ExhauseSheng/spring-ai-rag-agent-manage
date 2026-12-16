package com.example.ragagent.manage.admin.audit.entity;

import java.time.LocalDateTime;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

/**
 * 关键操作审计日志（V6 audit_log）。
 *
 * <p>一次操作一行，记录操作人快照、目标集合、结果统计与失败明细；
 * 表结构见 {@code V6__audit_log.sql}。</p>
 */
@TableName("audit_log")
public class AuditLog {

    @TableId(type = IdType.ASSIGN_ID)
    private Long id;
    private String eventType;
    private Long actorId;
    private String actorUsername;
    private String actorRole;
    private String targetType;
    private String targetIds;
    private String result;
    private Integer deletedCount;
    private Integer failedCount;
    private String failDetail;
    private String ip;
    private Long costMs;
    private LocalDateTime createdAt;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public String getEventType() { return eventType; }
    public void setEventType(String eventType) { this.eventType = eventType; }
    public Long getActorId() { return actorId; }
    public void setActorId(Long actorId) { this.actorId = actorId; }
    public String getActorUsername() { return actorUsername; }
    public void setActorUsername(String actorUsername) { this.actorUsername = actorUsername; }
    public String getActorRole() { return actorRole; }
    public void setActorRole(String actorRole) { this.actorRole = actorRole; }
    public String getTargetType() { return targetType; }
    public void setTargetType(String targetType) { this.targetType = targetType; }
    public String getTargetIds() { return targetIds; }
    public void setTargetIds(String targetIds) { this.targetIds = targetIds; }
    public String getResult() { return result; }
    public void setResult(String result) { this.result = result; }
    public Integer getDeletedCount() { return deletedCount; }
    public void setDeletedCount(Integer deletedCount) { this.deletedCount = deletedCount; }
    public Integer getFailedCount() { return failedCount; }
    public void setFailedCount(Integer failedCount) { this.failedCount = failedCount; }
    public String getFailDetail() { return failDetail; }
    public void setFailDetail(String failDetail) { this.failDetail = failDetail; }
    public String getIp() { return ip; }
    public void setIp(String ip) { this.ip = ip; }
    public Long getCostMs() { return costMs; }
    public void setCostMs(Long costMs) { this.costMs = costMs; }
    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
}