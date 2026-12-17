package com.example.ragagent.manage.admin.chat;

import java.util.ArrayList;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import tools.jackson.databind.ObjectMapper;

/**
 * {@link ChatStreamSink} 的 SSE 适配（Servlet MVC + SseEmitter）。
 *
 * <p>客户端断开（关页面/停止/超时/网络错误/写失败）统一触发一次 cancel 回调；
 * cancel 回调由 ChatService 注册，负责 dispose 上游 Flux 并记录部分用量。</p>
 */
public class SseChatStreamSink implements ChatStreamSink {

    private static final Logger log = LoggerFactory.getLogger(SseChatStreamSink.class);

    private final SseEmitter emitter;
    private final ObjectMapper objectMapper;
    private final List<Runnable> cancelActions = new ArrayList<>();
    private boolean finished = false;
    private boolean cancelled = false;

    public SseChatStreamSink(SseEmitter emitter, ObjectMapper objectMapper) {
        this.emitter = emitter;
        this.objectMapper = objectMapper;
        emitter.onCompletion(this::cancelIfUnfinished);
        emitter.onTimeout(() -> {
            cancelIfUnfinished();
            try {
                emitter.complete();
            } catch (Exception ignored) {
                // 已结束/已断开
            }
        });
        emitter.onError(t -> cancelIfUnfinished());
    }

    @Override
    public synchronized void send(String event, Object payload) {
        if (finished || cancelled) {
            return;
        }
        String json;
        try {
            json = objectMapper.writeValueAsString(payload);
        } catch (Exception e) {
            log.warn("SSE 事件序列化失败 event={} reason={}", event, e.getMessage());
            return;
        }
        try {
            emitter.send(SseEmitter.event().name(event).data(json, MediaType.TEXT_PLAIN));
        } catch (Exception e) {
            // 写失败基本等同客户端断开
            log.info("SSE 发送失败，按客户端断开处理 event={} reason={}", event, e.getMessage());
            cancelIfUnfinished();
        }
    }

    @Override
    public synchronized void complete() {
        if (finished) {
            return;
        }
        finished = true;
        try {
            emitter.complete();
        } catch (Exception ignored) {
            // 已断开
        }
    }

    @Override
    public synchronized void error(int code, String message) {
        if (finished) {
            return;
        }
        // 先发 error 事件再 complete（finished 置位前 send 才可用）
        String json;
        try {
            json = objectMapper.writeValueAsString(java.util.Map.of("code", code, "message", message));
            emitter.send(SseEmitter.event().name("error").data(json, MediaType.TEXT_PLAIN));
        } catch (Exception ignored) {
            // 客户端可能已断开
        }
        finished = true;
        try {
            emitter.complete();
        } catch (Exception ignored) {
            // 已断开
        }
    }

    @Override
    public synchronized void onCancel(Runnable action) {
        if (cancelled) {
            runQuietly(action);
            return;
        }
        if (finished) {
            return;
        }
        cancelActions.add(action);
    }

    private synchronized void cancelIfUnfinished() {
        if (finished || cancelled) {
            return;
        }
        cancelled = true;
        List<Runnable> actions = new ArrayList<>(cancelActions);
        for (Runnable action : actions) {
            runQuietly(action);
        }
    }

    private static void runQuietly(Runnable action) {
        try {
            action.run();
        } catch (Exception e) {
            log.warn("SSE cancel 回调异常 reason={}", e.getMessage());
        }
    }
}