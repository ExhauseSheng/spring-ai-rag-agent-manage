package com.example.ragagent.manage.admin.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.session.EventType;
import org.springframework.ai.session.Session;
import org.springframework.ai.session.SessionEvent;
import org.springframework.ai.session.SessionService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

import com.example.ragagent.manage.admin.chat.dto.ChatSessionView;
import com.example.ragagent.manage.admin.knowledge.KnowledgeBaseMapper;
import com.example.ragagent.manage.admin.knowledge.entity.KnowledgeBase;

/**
 * S24：助手历史消息的 messageKey 必须来自稳定的 ai_session_event id，
 * 两次读取（刷新）完全一致；synthetic 事件不出现。
 */
class ChatSessionServiceTest {

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    private static SessionEvent event(String id, String sessionId, org.springframework.ai.chat.messages.Message msg,
                                      boolean synthetic) {
        SessionEvent.Builder b = SessionEvent.builder()
                .id(id).sessionId(sessionId).timestamp(Instant.now())
                .type(EventType.MESSAGE).message(msg);
        if (synthetic) {
            b.metadata(SessionEvent.METADATA_SYNTHETIC, true);
        }
        return b.build();
    }

    @Test
    void historyAssistantMessageKeyIsStableAcrossReads() {
        SessionService sessionService = mock(SessionService.class);
        KnowledgeBaseMapper kbMapper = mock(KnowledgeBaseMapper.class);
        ChatSessionService service = new ChatSessionService(sessionService, kbMapper, mock(JdbcTemplate.class));

        SecurityContextHolder.getContext().setAuthentication(new TestingAuthenticationToken(
                1L, null, List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));
        when(kbMapper.selectById(9L)).thenReturn(new KnowledgeBase());
        when(sessionService.findOrCreate(any())).thenReturn(mock(Session.class));
        when(sessionService.getEvents("chat-1-9")).thenReturn(List.of(
                event("u1", "chat-1-9", new UserMessage("第一步是什么"), false),
                event("a1", "chat-1-9", new AssistantMessage("第一步是安装 Java 21"), false),
                event("x1", "chat-1-9", new AssistantMessage("内部摘要"), true),
                event("a2", "chat-1-9", new AssistantMessage("第二步是配置环境变量"), false)));

        ChatSessionView first = service.current(9L);
        ChatSessionView second = service.current(9L);

        assertThat(first.messages()).extracting(ChatSessionView.ChatMessageView::messageKey)
                .containsExactly(null, "e:a1", "e:a2");
        assertThat(second.messages()).extracting(ChatSessionView.ChatMessageView::messageKey)
                .containsExactly(null, "e:a1", "e:a2");
        // 同一事件 id 两次读取必须完全相同（刷新预显/幂等的关键）
        assertThat(second.messages().get(1).messageKey()).isEqualTo(first.messages().get(1).messageKey());
        assertThat(service.lastAssistantMessageKey("chat-1-9")).isEqualTo("e:a2");
    }
}