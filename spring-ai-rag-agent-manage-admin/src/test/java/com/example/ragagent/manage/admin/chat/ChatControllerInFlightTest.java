package com.example.ragagent.manage.admin.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import com.example.ragagent.manage.admin.chat.dto.ChatAskRequest;
import com.example.ragagent.manage.admin.ocr.OnlineActivityTracker;
import com.example.ragagent.manage.admin.testutil.Await;

import tools.jackson.databind.ObjectMapper;

/**
 * D3 锁：召回（embedding）在 streamAsk 内同步完成，计数覆盖 controller 方法体。
 * 长流进行中 inFlight==1，方法返回 0。
 *
 * <p>A3：原 800/250ms 固定等待改为「latch 让 mock 停住 + 条件等待」——慢机器不再假红，
 * 快机器不再白等。</p>
 */
class ChatControllerInFlightTest {

    @Test
    @Timeout(10)
    void inFlightIsOneDuringSlowSynchronousRecallAndZeroAfter() throws Exception {
        ChatService chatService = mock(ChatService.class);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(inv -> {
            entered.countDown();
            release.await(2, TimeUnit.SECONDS);
            return null;
        }).when(chatService).streamAsk(anyLong(), anyString(), any());

        OnlineActivityTracker tracker = new OnlineActivityTracker();
        ChatController controller = new ChatController(chatService, new ObjectMapper(), tracker);
        Thread request = new Thread(() -> controller.stream(1L, new ChatAskRequest("长流测试")));
        request.start();
        try {
            assertThat(entered.await(2, TimeUnit.SECONDS)).as("controller 已进入 streamAsk").isTrue();
            Await.until("inFlight==1", Duration.ofSeconds(2), () -> tracker.inFlight() == 1);
            assertThat(tracker.inFlight()).isEqualTo(1);
        } finally {
            release.countDown();
            request.join(3000L);
        }
        assertThat(request.isAlive()).as("请求线程必须已返回").isFalse();
        assertThat(tracker.inFlight()).isZero();
    }

    @Test
    void exceptionStillReleasesInFlight() {
        ChatService chatService = mock(ChatService.class);
        when(chatService.ask(anyLong(), anyString())).thenThrow(new RuntimeException("boom"));

        OnlineActivityTracker tracker = new OnlineActivityTracker();
        ChatController controller = new ChatController(chatService, new ObjectMapper(), tracker);
        assertThatThrownBy(() -> controller.ask(1L, new ChatAskRequest("x")))
                .hasMessageContaining("boom");
        assertThat(tracker.inFlight()).isZero();
    }
}