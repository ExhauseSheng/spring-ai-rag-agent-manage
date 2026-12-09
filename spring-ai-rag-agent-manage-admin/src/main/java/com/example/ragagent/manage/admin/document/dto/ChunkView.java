package com.example.ragagent.manage.admin.document.dto;

import java.time.LocalDateTime;

import com.example.ragagent.manage.admin.document.entity.DocumentChunk;

/**
 * 分段列表视图（功能设计 4.3 列：序号、内容、字数、来源位置）。
 */
public record ChunkView(
        Long id,
        int seq,
        String content,
        int charCount,
        String sourceRef,
        LocalDateTime updatedAt) {

    public static ChunkView from(DocumentChunk c) {
        return new ChunkView(c.getId(), c.getSeq(), c.getContent(),
                c.getCharCount() == null ? (c.getContent() == null ? 0 : c.getContent().length()) : c.getCharCount(),
                c.getSourceRef(), c.getUpdatedAt());
    }
}
