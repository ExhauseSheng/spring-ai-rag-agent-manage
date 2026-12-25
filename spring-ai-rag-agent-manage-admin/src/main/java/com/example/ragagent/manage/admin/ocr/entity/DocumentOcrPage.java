package com.example.ragagent.manage.admin.ocr.entity;

import java.time.LocalDateTime;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

/**
 * OCR 逐页结果（V16）：断点续跑的唯一事实源。
 *
 * <p>{@code contentHash} = 该页渲染 PNG 的 SHA-256；重跑时相同即复用、不再调侧车。
 * {@code updatedAt} 在 upsert 时显式刷新（ON UPDATE CURRENT_TIMESTAMP + 显式 NOW()），
 * 用于证明“重启续跑没有重跑第 1–N 页”。</p>
 */
@TableName("document_ocr_page")
public class DocumentOcrPage {

    @TableId(type = IdType.ASSIGN_ID)
    private Long id;
    private Long docId;
    private Integer pageNo;
    private String text;
    private String markdown;
    private Boolean isTable;
    private String contentHash;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public Long getDocId() { return docId; }
    public void setDocId(Long docId) { this.docId = docId; }
    public Integer getPageNo() { return pageNo; }
    public void setPageNo(Integer pageNo) { this.pageNo = pageNo; }
    public String getText() { return text; }
    public void setText(String text) { this.text = text; }
    public String getMarkdown() { return markdown; }
    public void setMarkdown(String markdown) { this.markdown = markdown; }
    public Boolean getIsTable() { return isTable; }
    public void setIsTable(Boolean isTable) { this.isTable = isTable; }
    public String getContentHash() { return contentHash; }
    public void setContentHash(String contentHash) { this.contentHash = contentHash; }
    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
    public LocalDateTime getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(LocalDateTime updatedAt) { this.updatedAt = updatedAt; }
}