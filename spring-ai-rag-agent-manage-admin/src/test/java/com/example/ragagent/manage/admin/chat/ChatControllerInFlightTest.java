package com.example.ragagent.manage.admin.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import com.example.ragagent.manage.admin.chat.dto.ChatAskRequest;
import com.example.ragagent.manage.admin.ocr.OcrLeaseService;
import com.example.ragagent.manage.admin.ocr.OnlineActivityTracker;

import tools.jackson.databind.ObjectMapper;

/**
 * D3 锁：召回（embedding）在 streamAsk 内同步完成，计数覆盖 controller 方法体。
 * 长流进行中 inFlight==1，方法返回 0。
 */
class ChatControllerInFlightTest {

    @Test
    void inFlightIsOneDuringSlowSynchronousRecallAndZeroAfter() throws Exception {
        ChatService chatService = mock(ChatService.class);
        OcrLeaseService lease = mock(OcrLeaseService.class);
        when(lease.awaitOnlineReady(anyLong())).thenReturn(true);
        doAnswer(inv -> {
            Thread.sleep(800L);
            return null;
        }).when(chatService).streamAsk(anyLong(), anyString(), any());

        OnlineActivityTracker tracker = new OnlineActivityTracker();
        ChatController controller = new ChatController(chatService, new ObjectMapper(), tracker, lease);
        Thread request = new Thread(() ->
                controller.stream(1L, new ChatAskRequest("长流测试")));
        request.start();
        Thread.sleep(250L);
        assertThat(tracker.inFlight()).isEqualTo(1);
        request.join(3000L);
        assertThat(tracker.inFlight()).isZero();
    }

    @Test
    void exceptionStillReleasesInFlight() {
        ChatService chatService = mock(ChatService.class);
        OcrLeaseService lease = mock(OcrLeaseService.class);
        when(lease.awaitOnlineReady(anyLong())).thenReturn(true);
        when(chatService.ask(anyLong(), anyString())).thenThrow(new RuntimeException("boom"));

        OnlineActivityTracker tracker = new OnlineActivityTracker();
        ChatController controller = new ChatController(chatService, new ObjectMapper(), tracker, lease);
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                controller.ask(1L, new ChatAskRequest("x"))).hasMessageContaining("boom");
        assertThat(tracker.inFlight()).isZero();
    }
}