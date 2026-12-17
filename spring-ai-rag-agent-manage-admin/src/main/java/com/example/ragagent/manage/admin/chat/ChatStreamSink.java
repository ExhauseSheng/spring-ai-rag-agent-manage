package com.example.ragagent.manage.admin.chat;

/**
 * 流式问答事件出口（P1.1 G8a）。
 *
 * <p>ChatService 只依赖此抽象发事件，不依赖 Servlet/SseEmitter；
 * Controller 用 {@link SseChatStreamSink} 适配 SSE，单测用假实现捕获事件序列。</p>
 */
public interface ChatStreamSink {

    /**
     * 发送一个 SSE 事件。
     *
     * @param event   事件名（meta / delta / done / error）
     * @param payload 可序列化为 JSON 的负载
     */
    void send(String event, Object payload);

    /** 正常结束（发送完 done 后调用）。 */
    void complete();

    /** 流中错误：发送 error 事件并结束。 */
    void error(int code, String message);

    /** 注册客户端断开/取消时的回调（用于 dispose 上游订阅 + 收尾）。 */
    void onCancel(Runnable action);
}