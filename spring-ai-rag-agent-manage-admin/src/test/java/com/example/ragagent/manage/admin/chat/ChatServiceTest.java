package com.example.ragagent.manage.admin.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.session.SessionService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

import com.example.ragagent.manage.admin.chat.dto.ChatAnswer;
import com.example.ragagent.manage.admin.common.BizException;
import com.example.ragagent.manage.admin.knowledge.KnowledgeBaseMapper;
import com.example.ragagent.manage.admin.knowledge.QaConfigService;
import com.example.ragagent.manage.admin.knowledge.entity.KnowledgeBase;
import com.example.ragagent.manage.admin.recall.RecallService;
import com.example.ragagent.manage.admin.recall.dto.RecallResult;

/**
 * 问答编排单测（排期 M4 工程验收项："拒答分支、引用两态"）。
 *
 * <p>纯 Mockito：模型调用点 {@link ChatService#callModel} 以 spy 覆写隔离真实模型；
 * 覆盖拒答不调模型、引用两态、引用编号去重/越界丢弃、502 友好错误、空问题 400。</p>
 */
class ChatServiceTest {

    private static final Long KB_ID = 2L;
    private static final Long UID = 1L;
    private static final String SESSION = "chat-1-2";

    private RecallService recallService;
    private QaConfigService qaConfigService;
    private ChatSessionService chatSessionService;
    private SessionService sessionService;
    private QaUsageService qaUsageService;
    private ChatService service;

    @BeforeEach
    void setUp() {
        recallService = mock(RecallService.class);
        qaConfigService = mock(QaConfigService.class);
        chatSessionService = mock(ChatSessionService.class);
        ChatClientProvider chatClientProvider = mock(ChatClientProvider.class);
        sessionService = mock(SessionService.class);
        qaUsageService = mock(QaUsageService.class);
        KnowledgeBaseMapper kbMapper = mock(KnowledgeBaseMapper.class);
        JdbcTemplate jdbc = mock(JdbcTemplate.class);

        SecurityContextHolder.getContext().setAuthentication(new TestingAuthenticationToken(
                UID, null, List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));
        when(kbMapper.selectById(KB_ID)).thenReturn(new KnowledgeBase());
        when(chatSessionService.ensureSession(UID, KB_ID)).thenReturn(SESSION);

        service = spy(new ChatService(recallService, qaConfigService, chatSessionService,
                chatClientProvider, sessionService, kbMapper, jdbc, qaUsageService,
                mock(com.example.ragagent.manage.admin.eval.QaTraceService.class),
                mock(com.example.ragagent.manage.admin.table.agent.ToolAgentService.class)));
    }

    private static ChatClientResponse response(String text) {
        ChatResponse chatResponse = new ChatResponse(List.of(new Generation(new AssistantMessage(text))));
        return ChatClientResponse.builder().chatResponse(chatResponse).build();
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    // ===== 桩辅助 =====

    private static QaConfigService.Full cfg(boolean citationEnabled) {
        return new QaConfigService.Full("默认系统提示词", 5, 0.5, citationEnabled, true);
    }

    private static RecallResult.Hit hit(int rank, long chunkId, String filename, int seq, String content) {
        return new RecallResult.Hit(rank, 0.9, 100L, filename, seq, chunkId, content);
    }

    private void stubRecall(List<RecallResult.Hit> hits) {
        when(recallService.recall(eq(KB_ID), anyString(), eq(5), eq(0.5), any()))
                .thenReturn(new RecallResult(5, 0.5, hits));
    }

    // ===== 拒答分支（不调模型） =====

    @Test
    void refusalBranchReturnsCannedAnswerWithoutCallingModel() {
        when(qaConfigService.effectiveFull(KB_ID)).thenReturn(cfg(true));
        stubRecall(List.of()); // 无分段过阈值

        ChatAnswer answer = service.ask(KB_ID, "完全无关的问题");

        assertThat(answer.refusal()).isTrue();
        assertThat(answer.answer()).isEqualTo(ChatService.REFUSAL_ANSWER);
        assertThat(answer.citations()).isEmpty();
        // A4.5 核心断言：拒答不调用模型
        verify(service, never()).callModelResponse(anyString(), anyString(), anyString());
        // 拒答也落历史（问题 + 话术各一条，共 2 次——M4-001：删除先前的重复 times(1) 断言）
        verify(sessionService, org.mockito.Mockito.times(2)).appendMessage(eq(SESSION), any());
    }

    @Test
    void generationRefusalTokenMapsToStandardAnswerWithoutCitations() {
        when(qaConfigService.effectiveFull(KB_ID)).thenReturn(cfg(true));
        stubRecall(List.of(hit(1, 11L, "制度.pdf", 3, "第一段原文")));
        doReturn(response(RefusalSignal.TOKEN)).when(service)
                .callModelResponse(eq(SESSION), anyString(), anyString());

        ChatAnswer answer = service.ask(KB_ID, "资料里没有的问题");

        assertThat(answer.refusal()).isTrue();
        assertThat(answer.answer()).isEqualTo(ChatService.REFUSAL_ANSWER);
        assertThat(answer.answer()).doesNotContain(RefusalSignal.TOKEN);
        assertThat(answer.citations()).isEmpty();
        // 生成层拒答仍是一次模型调用（不加调用次数）
        verify(service, org.mockito.Mockito.times(1))
                .callModelResponse(eq(SESSION), anyString(), anyString());
    }

    @Test
    void normalAnswerContainingTokenAsSubstringIsNotRefused() {
        when(qaConfigService.effectiveFull(KB_ID)).thenReturn(cfg(true));
        stubRecall(List.of(hit(1, 11L, "制度.pdf", 3, "第一段原文")));
        doReturn(response("正常答案提到 " + RefusalSignal.TOKEN + " 但不等于它 [1]。"))
                .when(service).callModelResponse(eq(SESSION), anyString(), anyString());

        ChatAnswer answer = service.ask(KB_ID, "制度问题");

        assertThat(answer.refusal()).isFalse();
        assertThat(answer.answer()).contains("正常答案");
        // 泄漏的 token 被替换，前端永远看不到原始标记
        assertThat(answer.answer()).doesNotContain(RefusalSignal.TOKEN);
    }

    // ===== 引用两态 =====

    @Test
    void citationsExtractedDedupedAndOutOfRangeDroppedWhenEnabled() {
        when(qaConfigService.effectiveFull(KB_ID)).thenReturn(cfg(true));
        stubRecall(List.of(
                hit(1, 11L, "制度.pdf", 3, "第一段原文"),
                hit(2, 22L, "手册.docx", 7, "第二段原文")));
        // 答案：引用 1、2，重复 1，越界 9（应丢弃）
        doReturn(response("结论甲 [1]。结论乙 [2]。再提 [1]。越界 [9]。"))
                .when(service).callModelResponse(eq(SESSION), anyString(), anyString());

        ChatAnswer answer = service.ask(KB_ID, "制度问题");

        assertThat(answer.refusal()).isFalse();
        assertThat(answer.citations()).hasSize(2);
        // 去重保序：首次出现顺序 1 → 2
        assertThat(answer.citations().get(0).rank()).isEqualTo(1);
        assertThat(answer.citations().get(0).filename()).isEqualTo("制度.pdf");
        assertThat(answer.citations().get(0).content()).isEqualTo("第一段原文");
        assertThat(answer.citations().get(1).rank()).isEqualTo(2);
        // 答案文本原样保留编号标记
        assertThat(answer.answer()).contains("[1]").contains("[2]");
    }

    @Test
    void citationsStrippedWhenSwitchOff() {
        when(qaConfigService.effectiveFull(KB_ID)).thenReturn(cfg(false));
        stubRecall(List.of(hit(1, 11L, "制度.pdf", 3, "第一段原文")));
        doReturn(response("结论 [1]")).when(service).callModelResponse(eq(SESSION), anyString(), anyString());

        ChatAnswer answer = service.ask(KB_ID, "制度问题");

        assertThat(answer.citations()).isEmpty();      // 引用列表剥离
        assertThat(answer.answer()).contains("[1]");   // 文本不动
    }

    // ===== 提示组装（编号注入）与系统提示词 =====

    @Test
    void promptContainsNumberedChunksAndKbSystemPrompt() {
        when(qaConfigService.effectiveFull(KB_ID)).thenReturn(cfg(true));
        stubRecall(List.of(
                hit(1, 11L, "制度.pdf", 3, "第一段原文"),
                hit(2, 22L, "手册.docx", 7, "第二段原文")));
        doReturn(response("回答 [1]")).when(service).callModelResponse(anyString(), anyString(), anyString());

        service.ask(KB_ID, "报销流程是什么");

        ArgumentCaptor<String> system = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> user = ArgumentCaptor.forClass(String.class);
        verify(service).callModelResponse(eq(SESSION), system.capture(), user.capture());
        // M4-002 修复后：库提示词 + 编号资料在 system（不落会话历史），
        // 用户消息只保留提问原文（刷新回显的用户气泡 = 干净问题）
        assertThat(system.getValue())
                .startsWith("默认系统提示词")
                .contains("[1] 来源：制度.pdf 分段#3").contains("第一段原文")
                .contains("[2] 来源：手册.docx 分段#7").contains("第二段原文");
        assertThat(user.getValue()).isEqualTo("报销流程是什么");
    }

    // ===== 异常与校验 =====

    @Test
    void modelFailureMappedToFriendly502() {
        when(qaConfigService.effectiveFull(KB_ID)).thenReturn(cfg(true));
        stubRecall(List.of(hit(1, 11L, "制度.pdf", 3, "第一段原文")));
        doThrow(new RuntimeException("connect timed out"))
                .when(service).callModelResponse(anyString(), anyString(), anyString());

        assertThatThrownBy(() -> service.ask(KB_ID, "制度问题"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("对话模型暂时不可用");
    }

    @Test
    void blankQuestionRejectedWith400() {
        assertThatThrownBy(() -> service.ask(KB_ID, "   "))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("请输入问题");
        verify(service, never()).callModelResponse(anyString(), anyString(), anyString());
    }
}