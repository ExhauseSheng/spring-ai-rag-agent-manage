package com.example.ragagent.manage.admin.knowledge.dto;

import java.time.LocalDateTime;

import com.example.ragagent.manage.admin.knowledge.entity.KnowledgeBase;

public record KbView(Long id, String name, String description, int docCount, int chunkCount,
                     Long createdBy, LocalDateTime createdAt) {

    public static KbView from(KnowledgeBase kb) {
        // M1 阶段文档/分段表未建，固定 0（见全局约束）
        return new KbView(kb.getId(), kb.getName(), kb.getDescription(), 0, 0,
                kb.getCreatedBy(), kb.getCreatedAt());
    }
}
