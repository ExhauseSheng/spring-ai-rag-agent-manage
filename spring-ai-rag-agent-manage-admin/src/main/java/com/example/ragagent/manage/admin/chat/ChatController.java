package com.example.ragagent.manage.admin.chat;

import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.example.ragagent.manage.admin.chat.dto.ChatAnswer;
import com.example.ragagent.manage.admin.chat.dto.ChatAskRequest;
import com.example.ragagent.manage.admin.common.Result;

import jakarta.validation.Valid;

/**
 * 问答接口（排期 M4 #2；接口契约 #15，按授权）。
 * POST /api/knowledge-bases/{kbId}/chat —— 一轮问答（服务端自动带历史并压缩）。
 */
@RestController
@RequestMapping("/api/knowledge-bases/{kbId}/chat")
public class ChatController {

    private final ChatService chatService;

    public ChatController(ChatService chatService) {
        this.chatService = chatService;
    }

    @PostMapping
    public Result<ChatAnswer> ask(@PathVariable Long kbId, @Valid @RequestBody ChatAskRequest request) {
        return Result.ok(chatService.ask(kbId, request.question()));
    }
}