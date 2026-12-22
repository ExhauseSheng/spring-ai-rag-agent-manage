package com.example.ragagent.manage.admin.chat;

import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import com.example.ragagent.manage.admin.chat.dto.ChatAnswer;
import com.example.ragagent.manage.admin.chat.dto.ChatAskRequest;
import com.example.ragagent.manage.admin.common.BizException;
import com.example.ragagent.manage.admin.common.Result;
import com.example.ragagent.manage.admin.ocr.OcrLeaseService;
import com.example.ragagent.manage.admin.ocr.OnlineActivityTracker;

import jakarta.validation.Valid;
import tools.jackson.databind.ObjectMapper;

/**
 * 问答接口（排期 M4 #2；接口契约 #15，按授权）。
 * POST /api/knowledge-bases/{kbId}/chat —— 一轮问答（服务端自动带历史并压缩）。
 * POST /api/knowledge-bases/{kbId}/chat/stream —— 流式问答（P1.1 G8a，SSE；老接口契约不变）。
 */
@RestController
@RequestMapping("/api/knowledge-bases/{kbId}/chat")
public class ChatController {

    /** SSE 连接超时（毫秒）；客户端断开由 SseEmitter 回调通知 sink 取消上游。 */
    private static final long SSE_TIMEOUT_MS = 180_000L;

    private final ChatService chatService;
    private final ObjectMapper objectMapper;
    private final OnlineActivityTracker activity;
    private final OcrLeaseService ocrLeaseService;

    public ChatController(ChatService chatService, ObjectMapper objectMapper,
                          OnlineActivityTracker activity, OcrLeaseService ocrLeaseService) {
        this.chatService = chatService;
        this.objectMapper = objectMapper;
        this.activity = activity;
        this.ocrLeaseService = ocrLeaseService;
    }

    /**
     * D3 计数点：召回（唯一使用 embedding 的环节）在 {@code ChatService.ask/streamAsk} 内同步完成；
     * LLM token 流不碰 embedding，因此计数只覆盖 controller 方法体。
     * <b>若将来把召回移入异步任务/emitter 回调，此处必须同步改为回调计数，并同时撤掉
     * “在飞 &gt;30s 陈旧放行”，否则 OCR 会在流式回答中途驱逐 embedding。</b>
     */
    @PostMapping
    public Result<ChatAnswer> ask(@PathVariable Long kbId, @Valid @RequestBody ChatAskRequest request) {
        activity.begin();
        try {
            awaitOcrWindow();
            return Result.ok(chatService.ask(kbId, request.question()));
        } finally {
            activity.end();
        }
    }

    /**
     * 流式问答（SSE）：事件 meta → delta* → done（或 error）。
     * 校验/召回/拒答判定在流开始前同步完成（异常走全局异常处理返回 400/403/404/502 JSON）。
     */
    @PostMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter stream(@PathVariable Long kbId, @Valid @RequestBody ChatAskRequest request) {
        // D3 计数点同上：召回在 streamAsk 内同步完成，token 流不碰 embedding；此处 finally 即危险窗口。
        activity.begin();
        try {
            awaitOcrWindow();
            SseEmitter emitter = new SseEmitter(SSE_TIMEOUT_MS);
            SseChatStreamSink sink = new SseChatStreamSink(emitter, objectMapper);
            chatService.streamAsk(kbId, request.question(), sink);
            return emitter;
        } finally {
            activity.end();
        }
    }

    /**
     * OCR 独占/重暖窗口：请求最多等 6s（侧车停+显存归还 ≤5s）；超时 503 中文提示。
     * 只有强制租约/异常边界才会走到 503，正常空闲优先路径不把 503 当默认。
     */
    private void awaitOcrWindow() {
        if (!ocrLeaseService.awaitOnlineReady(6000L)) {
            throw new BizException(503, "文档识别中，检索服务预计数秒后恢复，请稍后重试");
        }
    }
}