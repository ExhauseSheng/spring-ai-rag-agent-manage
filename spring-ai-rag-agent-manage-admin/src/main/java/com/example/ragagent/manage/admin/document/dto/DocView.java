package com.example.ragagent.manage.admin.document.dto;

import java.time.LocalDateTime;

import com.example.ragagent.manage.admin.document.entity.KbDocument;

/**
 * 文档列表/详情视图（功能设计 4.2 列：文件名、格式、大小、状态、分段数、上传人、上传时间、操作）。
 * id 为雪花 Long，经全局 Jackson 定制以字符串下发（M1-001）。
 */
public record DocView(
        Long id,
        String filename,
        String ext,
        Long sizeBytes,
        String status,
        String failReason,
        String ocrStatus,
        Integer ocrPagesDone,
        Integer ocrPagesTotal,
        String ocrEngine,
        String ocrFailReason,
        int chunkCount,
        String splitStrategy,
        int splitTargetLength,
        int splitOverlap,
        int splitHeadingLevel,
        String uploadedByName,
        LocalDateTime createdAt) {

    public static DocView from(KbDocument d, int chunkCount, String uploadedByName) {
        return new DocView(
                d.getId(), d.getFilename(), d.getExt(), d.getSizeBytes(),
                d.getStatus(), d.getFailReason(),
                d.getOcrStatus(), d.getOcrPagesDone(), d.getOcrPagesTotal(),
                d.getOcrEngine(), d.getOcrFailReason(), chunkCount,
                d.getSplitStrategy(),
                d.getSplitTargetLength() == null ? 500 : d.getSplitTargetLength(),
                d.getSplitOverlap() == null ? 50 : d.getSplitOverlap(),
                d.getSplitHeadingLevel() == null ? 2 : d.getSplitHeadingLevel(),
                uploadedByName, d.getCreatedAt());
    }
}
