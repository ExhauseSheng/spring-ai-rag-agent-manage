package com.example.ragagent.manage.admin.knowledge.dto;

import java.time.LocalDateTime;

import com.example.ragagent.manage.admin.chunk.SplitStrategyType;
import com.example.ragagent.manage.admin.knowledge.entity.KnowledgeBase;

/**
 * 知识库视图（功能设计 4.1 列：名称、描述、文档数、分段数、创建人、创建时间）。
 * M2 起 docCount/chunkCount 为真实统计（M1 为占位 0），并携带默认分段策略供上传弹窗带出。
 */
public record KbView(
        Long id,
        String name,
        String description,
        int docCount,
        int chunkCount,
        Long createdBy,
        LocalDateTime createdAt,
        String defaultStrategy,
        int defaultTargetLength,
        int defaultOverlap,
        int defaultHeadingLevel) {

    /** 新建/编辑响应用（计数传实际值或 0）。 */
    public static KbView from(KnowledgeBase kb, int docCount, int chunkCount) {
        return new KbView(
                kb.getId(), kb.getName(), kb.getDescription(), docCount, chunkCount,
                kb.getCreatedBy(), kb.getCreatedAt(),
                SplitStrategyType.from(kb.getDefaultStrategy()).name(),
                kb.getDefaultTargetLength() == null ? 500 : kb.getDefaultTargetLength(),
                kb.getDefaultOverlap() == null ? 50 : kb.getDefaultOverlap(),
                kb.getDefaultHeadingLevel() == null ? 2 : kb.getDefaultHeadingLevel());
    }

    /** 无计数上下文时的快捷构造（新建刚插入，计数必然 0）。 */
    public static KbView from(KnowledgeBase kb) {
        return from(kb, 0, 0);
    }
}
