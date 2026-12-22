package com.example.ragagent.manage.admin.document.entity;

import java.time.LocalDateTime;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

/**
 * 文档实体（V2__init_m2.sql document 表）。
 * 存原始文件元数据 + 解析状态机字段 + 文档级分段策略（重解析沿用）。
 */
@TableName("document")
public class KbDocument {

    @TableId(type = IdType.ASSIGN_ID)
    private Long id;
    private Long kbId;
    private String filename;
    private String ext;
    private Long sizeBytes;
    /** StorageService objectKey（{kbId}/{docId}/{uuid}{ext}） */
    private String storedPath;
    /** {@link com.example.ragagent.manage.admin.document.ParseStatus} 枚举名 */
    private String status;
    private String failReason;
    /** 原始文件字节 SHA-256（V14；存量 NULL，仅新上传写入）。 */
    private String contentHash;
    /** OCR 状态（V14）：PENDING/RUNNING/SUCCESS/PARTIAL/FAILED；NULL = 无需 OCR。 */
    private String ocrStatus;
    private Integer ocrPagesTotal;
    private Integer ocrPagesDone;
    /** OCR 引擎版本常量（代码常量，不查库/不查文件）。 */
    private String ocrEngine;
    private String ocrFailReason;
    private String splitStrategy;
    private Integer splitTargetLength;
    private Integer splitOverlap;
    private Integer splitHeadingLevel;
    private Long uploadedBy;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public Long getKbId() { return kbId; }
    public void setKbId(Long kbId) { this.kbId = kbId; }
    public String getFilename() { return filename; }
    public void setFilename(String filename) { this.filename = filename; }
    public String getExt() { return ext; }
    public void setExt(String ext) { this.ext = ext; }
    public Long getSizeBytes() { return sizeBytes; }
    public void setSizeBytes(Long sizeBytes) { this.sizeBytes = sizeBytes; }
    public String getStoredPath() { return storedPath; }
    public void setStoredPath(String storedPath) { this.storedPath = storedPath; }
    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
    public String getFailReason() { return failReason; }
    public void setFailReason(String failReason) { this.failReason = failReason; }
    public String getContentHash() { return contentHash; }
    public void setContentHash(String contentHash) { this.contentHash = contentHash; }
    public String getOcrStatus() { return ocrStatus; }
    public void setOcrStatus(String ocrStatus) { this.ocrStatus = ocrStatus; }
    public Integer getOcrPagesTotal() { return ocrPagesTotal; }
    public void setOcrPagesTotal(Integer ocrPagesTotal) { this.ocrPagesTotal = ocrPagesTotal; }
    public Integer getOcrPagesDone() { return ocrPagesDone; }
    public void setOcrPagesDone(Integer ocrPagesDone) { this.ocrPagesDone = ocrPagesDone; }
    public String getOcrEngine() { return ocrEngine; }
    public void setOcrEngine(String ocrEngine) { this.ocrEngine = ocrEngine; }
    public String getOcrFailReason() { return ocrFailReason; }
    public void setOcrFailReason(String ocrFailReason) { this.ocrFailReason = ocrFailReason; }
    public String getSplitStrategy() { return splitStrategy; }
    public void setSplitStrategy(String splitStrategy) { this.splitStrategy = splitStrategy; }
    public Integer getSplitTargetLength() { return splitTargetLength; }
    public void setSplitTargetLength(Integer splitTargetLength) { this.splitTargetLength = splitTargetLength; }
    public Integer getSplitOverlap() { return splitOverlap; }
    public void setSplitOverlap(Integer splitOverlap) { this.splitOverlap = splitOverlap; }
    public Integer getSplitHeadingLevel() { return splitHeadingLevel; }
    public void setSplitHeadingLevel(Integer splitHeadingLevel) { this.splitHeadingLevel = splitHeadingLevel; }
    public Long getUploadedBy() { return uploadedBy; }
    public void setUploadedBy(Long uploadedBy) { this.uploadedBy = uploadedBy; }
    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
    public LocalDateTime getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(LocalDateTime updatedAt) { this.updatedAt = updatedAt; }
}
