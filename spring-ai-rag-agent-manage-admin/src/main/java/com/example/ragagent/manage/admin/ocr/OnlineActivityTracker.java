package com.example.ragagent.manage.admin.ocr;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 在线问答活动信号（S39 空闲优先）。
 *
 * <p><b>D3 裁决（写死）</b>：召回（唯一使用 embedding 的环节）在
 * {@code ChatService.streamAsk} 内同步完成；LLM token 流不碰 embedding，
 * 因此计数只覆盖 controller 方法体。**若将来把召回移入异步任务/emitter 回调，
 * 此处必须同步改为回调计数，并同时撤掉“在飞 &gt;30s 陈旧放行”，否则 OCR 会在
 * 流式回答中途驱逐 embedding。**</p>
 *
 * <p>陈旧 &gt;30s 只 WARN，<b>仍然保持真实计数</b>：泄漏时 OCR 始终让路（牺牲 OCR、保问答），
 * 绝不因“超时”把 inFlight 当成 0 自动放行——否则会在长回答期间驱逐 embedding，
 * 导致“embedding 重载 + OCR 侧车”同时占用而 OOM。</p>
 */
@Component
public class OnlineActivityTracker {

    private static final Logger log = LoggerFactory.getLogger(OnlineActivityTracker.class);

    static final long STALE_MS = 30_000L;

    private final AtomicInteger inFlight = new AtomicInteger();
    private final AtomicLong lastChatAt = new AtomicLong(0L);
    private final AtomicLong oldestInFlightAt = new AtomicLong(0L);
    private volatile long lastStaleWarnAt = 0L;

    public void begin() {
        long now = System.currentTimeMillis();
        int nowInFlight = inFlight.incrementAndGet();
        if (nowInFlight == 1) {
            oldestInFlightAt.set(now);
        }
        lastChatAt.set(now);
    }

    public void end() {
        int left = inFlight.updateAndGet(v -> v > 0 ? v - 1 : 0);
        if (left == 0) {
            oldestInFlightAt.set(0L);
        }
    }

    public int inFlight() {
        return inFlight.get();
    }

    public long lastChatAt() {
        return lastChatAt.get();
    }

    /** 租约判定：返回真实在飞数；>30s 只 WARN，**不返回 0**（泄漏时牺牲 OCR、保问答）。 */
    public int effectiveInFlight(long now) {
        int current = inFlight.get();
        long oldest = oldestInFlightAt.get();
        if (current > 0 && oldest > 0 && now - oldest > STALE_MS) {
            if (now - lastStaleWarnAt >= 60_000L) {
                lastStaleWarnAt = now;
                log.warn("在线问答在飞计数疑似泄漏（保持计数，OCR 让路；不自动放行）"
                        + " inFlight={} oldestAt={} lastChatAt={}", current, oldest, lastChatAt.get());
            }
        }
        return current;
    }

    public boolean isIdle(long now, long idleMs) {
        return effectiveInFlight(now) == 0 && now - lastChatAt.get() >= idleMs;
    }
}