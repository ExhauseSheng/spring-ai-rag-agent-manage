package com.example.ragagent.manage.admin.chat.dto;

import java.util.List;

/**
 * 当前会话视图（接口契约 #15a；功能设计 4.6"刷新/重登后可继续"）。
 *
 * @param sessionId 会话标识（服务端按 用户×知识库 维度约定，前端原样回传）
 * @param messages  全量历史消息（事件溯源存储，压缩不影响回显——技术报告 §3.7.4）
 */
public record ChatSessionView(String sessionId, List<ChatMessageView> messages) {

    /**
     * 单条历史消息（role: user | assistant）。
     */
    public record ChatMessageView(String role, String content) {
    }
}