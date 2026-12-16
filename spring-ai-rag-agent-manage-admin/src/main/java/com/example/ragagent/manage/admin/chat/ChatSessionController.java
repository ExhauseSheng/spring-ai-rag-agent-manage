package com.example.ragagent.manage.admin.chat;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.example.ragagent.manage.admin.common.Result;
import com.example.ragagent.manage.admin.chat.dto.ChatSessionView;

/**
 * 会话读取/新建接口（排期 M4 #1；接口契约 #15a，按授权）。
 * - GET  /api/knowledge-bases/{kbId}/chat-session  当前会话 + 全量历史（刷新可续）
 * - POST /api/knowledge-bases/{kbId}/chat-session  "新建对话"（清空历史与摘要）
 */
@RestController
@RequestMapping("/api/knowledge-bases/{kbId}/chat-session")
public class ChatSessionController {

    private final ChatSessionService chatSessionService;

    public ChatSessionController(ChatSessionService chatSessionService) {
        this.chatSessionService = chatSessionService;
    }

    @GetMapping
    public Result<ChatSessionView> current(@PathVariable Long kbId) {
        return Result.ok(chatSessionService.current(kbId));
    }

    @PostMapping
    public Result<ChatSessionView> reset(@PathVariable Long kbId) {
        return Result.ok(chatSessionService.reset(kbId));
    }
}