package com.example.ragagent.manage.admin.knowledge.entity;

import java.time.LocalDateTime;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

@TableName("knowledge_base")
public class KnowledgeBase {

    @TableId(type = IdType.ASSIGN_ID)
    private Long id;
    private String name;
    private String description;
    private Long createdBy;
    // ===== M2：库级默认分段策略（V2 迁移新增；上传弹窗带出，仅影响新上传文档）=====
    private String defaultStrategy;
    private Integer defaultTargetLength;
    private Integer defaultOverlap;
    private Integer defaultHeadingLevel;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public String getName() { return name; }
    public void setName(String name) { this.name = name; }
    public String getDescription() { return description; }
    public void setDescription(String description) { this.description = description; }
    public Long getCreatedBy() { return createdBy; }
    public void setCreatedBy(Long createdBy) { this.createdBy = createdBy; }
    public String getDefaultStrategy() { return defaultStrategy; }
    public void setDefaultStrategy(String defaultStrategy) { this.defaultStrategy = defaultStrategy; }
    public Integer getDefaultTargetLength() { return defaultTargetLength; }
    public void setDefaultTargetLength(Integer defaultTargetLength) { this.defaultTargetLength = defaultTargetLength; }
    public Integer getDefaultOverlap() { return defaultOverlap; }
    public void setDefaultOverlap(Integer defaultOverlap) { this.defaultOverlap = defaultOverlap; }
    public Integer getDefaultHeadingLevel() { return defaultHeadingLevel; }
    public void setDefaultHeadingLevel(Integer defaultHeadingLevel) { this.defaultHeadingLevel = defaultHeadingLevel; }
    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
    public LocalDateTime getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(LocalDateTime updatedAt) { this.updatedAt = updatedAt; }
}
