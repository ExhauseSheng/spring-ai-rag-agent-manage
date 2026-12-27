package com.example.ragagent.manage.admin.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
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
import com.example.ragagent.manage.admin.table.agent.ToolAgentService;

import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

/**
 * P1.1 G8a 流式问答单测：事件序列、拒答不调模型、断连取消与部分用量、assistant 只落库一次。
 */
class ChatStreamServiceTest {

    private static final Long KB_ID = 2L;
    private static final Long UID = 1L;
    private static final String SESSION = "chat-1-2";

    private RecallService recallService;
    private QaConfigService qaConfigService;
    private ChatSessionService chatSessionService;
    private SessionService sessionService;
    private QaUsageService qaUsageService;
    private ToolAgentService toolAgentService;
    private ChatService service;

    /** 捕获事件与取消回调的假 sink。 */
    static class FakeSink implements ChatStreamSink {
        final List<String> events = new ArrayList<>();
        final List<Object> payloads = new ArrayList<>();
        final List<Runnable> cancelActions = new ArrayList<>();
        boolean completed;
        boolean errored;
        int errorCode;
        String errorMessage;
        boolean cancelled;

        @Override
        public void send(String event, Object payload) {
            events.add(event);
            payloads.add(payload);
        }

        @Override
        public void complete() {
            completed = true;
        }

        @Override
        public void error(int code, String message) {
            errored = true;
            errorCode = code;
            errorMessage = message;
            events.add("error");
        }

        @Override
        public void onCancel(Runnable action) {
            cancelActions.add(action);
        }

        void cancel() {
            cancelled = true;
            for (Runnable r : cancelActions) {
                r.run();
            }
        }

        Object payload(String event) {
            int idx = events.lastIndexOf(event);
            return idx >= 0 ? payloads.get(idx) : null;
        }
    }

    @BeforeEach
    void setUp() {
        recallService = mock(RecallService.class);
        qaConfigService = mock(QaConfigService.class);
        chatSessionService = mock(ChatSessionService.class);
        ChatClientProvider chatClientProvider = mock(ChatClientProvider.class);
        sessionService = mock(SessionService.class);
        qaUsageService = mock(QaUsageService.class);
        toolAgentService = mock(ToolAgentService.class);
        KnowledgeBaseMapper kbMapper = mock(KnowledgeBaseMapper.class);
        JdbcTemplate jdbc = mock(JdbcTemplate.class);

        SecurityContextHolder.getContext().setAuthentication(new TestingAuthenticationToken(
                UID, null, List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));
        when(kbMapper.selectById(KB_ID)).thenReturn(new KnowledgeBase());
        when(chatSessionService.ensureSession(UID, KB_ID)).thenReturn(SESSION);

        service = spy(new ChatService(recallService, qaConfigService, chatSessionService,
                chatClientProvider, sessionService, kbMapper, jdbc, qaUsageService,
                mock(com.example.ragagent.manage.admin.eval.QaTraceService.class),
                toolAgentService));
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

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

    private static ChatClientResponse response(String text, Integer prompt, Integer completion, Long cacheRead) {
        ChatResponseMetadata.Builder mb = ChatResponseMetadata.builder().model("deepseek-flash");
        if (prompt != null) {
            mb.usage(new DefaultUsage(prompt, completion, prompt + completion, null, cacheRead, 0L));
        }
        ChatResponse cr = new ChatResponse(List.of(new Generation(new AssistantMessage(text))), mb.build());
        return ChatClientResponse.builder().chatResponse(cr).build();
    }

    @Test
    @SuppressWarnings("unchecked")
    void streamEmitsMetaDeltaDoneAndPersistsAssistantOnlyViaSessionAdvisor() {
        when(qaConfigService.effectiveFull(KB_ID)).thenReturn(cfg(true));
        stubRecall(List.of(hit(1, 11L, "制度.pdf", 3, "第一段原文")));
        when(qaUsageService.extract(any())).thenReturn(
                new QaUsageService.UsageSnapshot(1000, 100, 1100, 896, 0, "deepseek-flash"));
        when(qaUsageService.recordWithId(anyLong(), anyString(), anyLong(), any(), anyLong(), anyBoolean(), any()))
                .thenReturn(new QaUsageService.UsageRecord(
                        new QaUsageService.Cost(896, 104, new BigDecimal("0.00010000"), "OFFPEAK"), 1L));

        QaUsageService.UsageSnapshot usage = new QaUsageService.UsageSnapshot(
                1000, 100, 1100, 896, 0, "deepseek-flash");
        when(qaUsageService.extract(any())).thenReturn(usage);
        doReturn(Flux.just(response("结论", 1000, 40, 896L), response(" [1]", 1000, 100, 896L)))
                .when(service).callModelStream(eq(SESSION), anyString(), anyString());

        FakeSink sink = new FakeSink();
        service.streamAsk(KB_ID, "制度问题", sink);

        // S42 复核拍板：普通文本零延迟，逐 delta 下发（不做固定 holdback）
        assertThat(sink.events).containsExactly("meta", "delta", "delta", "done");
        assertThat(sink.completed).isTrue();
        assertThat(sink.errored).isFalse();

        java.util.Map<String, Object> meta = (java.util.Map<String, Object>) sink.payload("meta");
        assertThat(meta.get("sessionId")).isEqualTo(SESSION);
        assertThat(meta.get("refusal")).isEqualTo(false);

        java.util.Map<String, Object> done = (java.util.Map<String, Object>) sink.payload("done");
        assertThat(done.get("refusal")).isEqualTo(false);
        List<ChatAnswer.Citation> citations = (List<ChatAnswer.Citation>) done.get("citations");
        assertThat(citations).hasSize(1);
        assertThat(citations.get(0).rank()).isEqualTo(1);

        // 流式路径不手工写会话；Session 顾问 adviseStream 负责落库一次
        verify(sessionService, never()).appendMessage(anyString(), any());
        // 用量落库一次，非 partial
        ArgumentCaptor<Boolean> partial = ArgumentCaptor.forClass(Boolean.class);
        verify(qaUsageService, times(1)).recordWithId(eq(KB_ID), eq(SESSION), eq(UID), any(),
                anyLong(), partial.capture(), any(LocalDateTime.class));
        assertThat(partial.getValue()).isFalse();
    }

    @Test
    @SuppressWarnings("unchecked")
    void toolPlanSkipsRecallAndStreamsStage2WithToolMeta() {
        when(qaConfigService.effectiveFull(KB_ID)).thenReturn(cfg(true));
        QaUsageService.UsageSnapshot stage1 = new QaUsageService.UsageSnapshot(
                100, 20, 120, 0, 0, "deepseek-flash");
        Map<String, Object> toolMeta = new java.util.LinkedHashMap<>();
        toolMeta.put("route", "tool");
        toolMeta.put("rule", "TABLE_COUNT");
        toolMeta.put("calls", 1);
        toolMeta.put("tableIds", List.of("1001"));
        RecallResult toolRecall = new RecallResult(0, 0.0, List.of(), "表格问题", 999L, 0, 0,
                false, "TOOL", false, false, false, false, false, false, 0, null, null, false);
        ToolAgentService.Plan plan = new ToolAgentService.Plan(
                "<<<TOOL_RESULTS_DATA_ONLY>>>\n{\"results\":[]}\n<<<END_TOOL_RESULTS>>>\n\n规则",
                toolMeta, toolRecall, stage1, LocalDateTime.now(), 12L, 1, List.of(1001L));
        when(toolAgentService.tryHandle(eq(KB_ID), eq(UID), eq("表格问题"), eq(SESSION)))
                .thenReturn(plan);
        when(qaUsageService.extract(any())).thenReturn(new QaUsageService.UsageSnapshot(
                1000, 10, 1010, 0, 0, "deepseek-flash"));
        when(qaUsageService.recordMergedWithId(anyLong(), anyString(), anyLong(), any(), any(),
                any(), anyLong(), anyBoolean(), any()))
                .thenReturn(new QaUsageService.UsageRecord(
                        new QaUsageService.Cost(0, 1000, new BigDecimal("0.00010000"), "OFFPEAK"),
                        11L));
        ArgumentCaptor<String> system = ArgumentCaptor.forClass(String.class);
        doReturn(Flux.just(response("答案", 1000, 10, 0L)))
                .when(service).callModelStream(eq(SESSION), system.capture(), eq("表格问题"));

        FakeSink sink = new FakeSink();
        service.streamAsk(KB_ID, "表格问题", sink);

        verify(recallService, never()).recall(anyLong(), anyString(),
                org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.anyDouble(),
                anyString());
        assertThat(system.getValue())
                .contains("<<<TOOL_RESULTS_DATA_ONLY>>>")
                .contains("<<<END_TOOL_RESULTS>>>")
                .contains(RefusalSignal.TOKEN);

        Map<String, Object> meta = (Map<String, Object>) sink.payload("meta");
        assertThat(meta.get("refusal")).isEqualTo(false);
        assertThat((Map<String, Object>) meta.get("toolAgent"))
                .containsEntry("route", "tool").containsEntry("tableIds", List.of("1001"));
        Map<String, Object> done = (Map<String, Object>) sink.payload("done");
        assertThat(done.get("toolAgent")).isEqualTo(toolMeta);
        // Stage1+Stage2 合并 usage 落库一次（Stage1 缺失不虚增由 QaUsageService 保证）
        verify(qaUsageService, times(1)).recordMergedWithId(eq(KB_ID), eq(SESSION), eq(UID),
                eq(stage1), any(LocalDateTime.class), any(), anyLong(), eq(false), any());
        // Stage2 只发 system+user，raw tool messages 不落会话
        verify(sessionService, never()).appendMessage(anyString(), any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void streamDoneCarriesUsageFromModelMetadata() {
        // S47：流式末帧 usage 必须透传到 done 事件（千帆 include_usage=true 才会回）
        when(qaConfigService.effectiveFull(KB_ID)).thenReturn(cfg(true));
        stubRecall(List.of(hit(1, 11L, "制度.pdf", 3, "第一段原文")));
        QaUsageService.UsageSnapshot usage = new QaUsageService.UsageSnapshot(
                1200, 80, 1280, 0, 0, "deepseek-v4.1-flash-1214");
        when(qaUsageService.extract(any())).thenReturn(usage);
        when(qaUsageService.recordWithId(anyLong(), anyString(), anyLong(), any(), anyLong(), anyBoolean(), any()))
                .thenReturn(new QaUsageService.UsageRecord(
                        new QaUsageService.Cost(0, 1200, new BigDecimal("0.00090000"), "OFFPEAK"), 9L));
        doReturn(Flux.just(response("结论 [1]", 1200, 80, 0L)))
                .when(service).callModelStream(eq(SESSION), anyString(), anyString());

        FakeSink sink = new FakeSink();
        service.streamAsk(KB_ID, "制度问题", sink);

        java.util.Map<String, Object> done = (java.util.Map<String, Object>) sink.payload("done");
        java.util.Map<String, Object> usagePayload = (java.util.Map<String, Object>) done.get("usage");
        assertThat(usagePayload).as("流式 done 必须带 usage").isNotNull();
        assertThat(usagePayload.get("model")).isEqualTo("deepseek-v4.1-flash-1214");
        assertThat(usagePayload.get("promptTokens")).isEqualTo(1200);
        assertThat(usagePayload.get("completionTokens")).isEqualTo(80);
    }

    @Test
    @SuppressWarnings("unchecked")
    void streamGenerationRefusalTokenBecomesStandardRefusal() {
        when(qaConfigService.effectiveFull(KB_ID)).thenReturn(cfg(true));
        stubRecall(List.of(hit(1, 11L, "制度.pdf", 3, "第一段原文")));
        when(qaUsageService.extract(any())).thenReturn(
                new QaUsageService.UsageSnapshot(1000, 20, 1020, 0, 0, "deepseek-flash"));
        when(qaUsageService.recordWithId(anyLong(), anyString(), anyLong(), any(), anyLong(), anyBoolean(), any()))
                .thenReturn(new QaUsageService.UsageRecord(
                        new QaUsageService.Cost(0, 1000, new BigDecimal("0.00010000"), "OFFPEAK"), 3L));
        // token 被拆成两段 delta，验证缓冲判定
        String t = RefusalSignal.TOKEN;
        doReturn(Flux.just(response(t.substring(0, 8), 1000, 10, 0L),
                        response(t.substring(8), 1000, 20, 0L)))
                .when(service).callModelStream(eq(SESSION), anyString(), anyString());

        FakeSink sink = new FakeSink();
        service.streamAsk(KB_ID, "资料里没有的问题", sink);

        assertThat(sink.completed).isTrue();
        java.util.Map<String, Object> done = (java.util.Map<String, Object>) sink.payload("done");
        assertThat(done.get("refusal")).isEqualTo(true);
        assertThat((List<ChatAnswer.Citation>) done.get("citations")).isEmpty();
        // 前端只看到标准话术，绝无原始 token
        List<Object> deltas = sink.payloads.stream()
                .filter(p -> p instanceof java.util.Map<?, ?> m && m.containsKey("content"))
                .toList();
        assertThat(deltas).hasSize(1);
        assertThat(((java.util.Map<String, Object>) deltas.get(0)).get("content"))
                .isEqualTo(ChatService.REFUSAL_ANSWER);
        assertThat(sink.payloads.stream().map(String::valueOf).toList().toString())
                .doesNotContain(RefusalSignal.TOKEN);
    }

    @Test
    @SuppressWarnings("unchecked")
    void streamModelOutputtingStandardPhraseIsMappedWithoutDuplicate() {
        when(qaConfigService.effectiveFull(KB_ID)).thenReturn(cfg(true));
        stubRecall(List.of(hit(1, 11L, "制度.pdf", 3, "第一段原文")));
        when(qaUsageService.extract(any())).thenReturn(
                new QaUsageService.UsageSnapshot(1000, 20, 1020, 0, 0, "deepseek-flash"));
        when(qaUsageService.recordWithId(anyLong(), anyString(), anyLong(), any(), anyLong(), anyBoolean(), any()))
                .thenReturn(new QaUsageService.UsageRecord(
                        new QaUsageService.Cost(0, 1000, new BigDecimal("0.00010000"), "OFFPEAK"), 4L));
        String phrase = ChatService.REFUSAL_ANSWER;
        doReturn(Flux.just(response(phrase.substring(0, 5), 1000, 10, 0L),
                        response(phrase.substring(5), 1000, 20, 0L)))
                .when(service).callModelStream(eq(SESSION), anyString(), anyString());

        FakeSink sink = new FakeSink();
        service.streamAsk(KB_ID, "资料里没有的问题", sink);

        java.util.Map<String, Object> done = (java.util.Map<String, Object>) sink.payload("done");
        assertThat(done.get("refusal")).isEqualTo(true);
        long deltaCount = sink.events.stream().filter("delta"::equals).count();
        // 话术只发一次（缓冲期间不发，完成时补发一次）
        assertThat(deltaCount).isEqualTo(1);
        java.util.Map<String, Object> delta = (java.util.Map<String, Object>) sink.payload("delta");
        assertThat(delta.get("content")).isEqualTo(ChatService.REFUSAL_ANSWER);
    }

    @Test
    @SuppressWarnings("unchecked")
    void streamShortPrefixOfRefusalPhraseIsFlushedNotEmpty() {
        // 复核必修：模型少打句号（11 字，是标准话术前缀但不全等）→ 不能吐空气泡
        when(qaConfigService.effectiveFull(KB_ID)).thenReturn(cfg(true));
        stubRecall(List.of(hit(1, 11L, "制度.pdf", 3, "第一段原文")));
        when(qaUsageService.extract(any())).thenReturn(
                new QaUsageService.UsageSnapshot(1000, 10, 1010, 0, 0, "deepseek-flash"));
        when(qaUsageService.recordWithId(anyLong(), anyString(), anyLong(), any(), anyLong(), anyBoolean(), any()))
                .thenReturn(new QaUsageService.UsageRecord(
                        new QaUsageService.Cost(0, 1000, new BigDecimal("0.00005000"), "OFFPEAK"), 5L));
        String shortPhrase = ChatService.REFUSAL_ANSWER.substring(0, ChatService.REFUSAL_ANSWER.length() - 1);
        doReturn(Flux.just(response(shortPhrase, 1000, 10, 0L)))
                .when(service).callModelStream(eq(SESSION), anyString(), anyString());

        FakeSink sink = new FakeSink();
        service.streamAsk(KB_ID, "资料里没有的问题", sink);

        String streamed = sink.payloads.stream()
                .filter(p -> p instanceof java.util.Map<?, ?> m && m.containsKey("content"))
                .map(p -> String.valueOf(((java.util.Map<?, ?>) p).get("content")))
                .collect(java.util.stream.Collectors.joining());
        assertThat(streamed).as("流结束必须补发缓冲内容，不能是空气泡").isEqualTo(shortPhrase);
        java.util.Map<String, Object> done = (java.util.Map<String, Object>) sink.payload("done");
        assertThat(done.get("refusal")).isEqualTo(false);
    }

    @Test
    @SuppressWarnings("unchecked")
    void streamTokenSplitAcrossDeltasNeverLeaks() {
        when(qaConfigService.effectiveFull(KB_ID)).thenReturn(cfg(true));
        stubRecall(List.of(hit(1, 11L, "制度.pdf", 3, "第一段原文")));
        when(qaUsageService.extract(any())).thenReturn(
                new QaUsageService.UsageSnapshot(1000, 10, 1010, 0, 0, "deepseek-flash"));
        when(qaUsageService.recordWithId(anyLong(), anyString(), anyLong(), any(), anyLong(), anyBoolean(), any()))
                .thenReturn(new QaUsageService.UsageRecord(
                        new QaUsageService.Cost(0, 1000, new BigDecimal("0.00005000"), "OFFPEAK"), 6L));
        String t = RefusalSignal.TOKEN;
        doReturn(Flux.just(response("正常回答：" + t.substring(0, 6), 1000, 5, 0L),
                        response(t.substring(6), 1000, 10, 0L)))
                .when(service).callModelStream(eq(SESSION), anyString(), anyString());

        FakeSink sink = new FakeSink();
        service.streamAsk(KB_ID, "制度问题", sink);

        String all = sink.payloads.stream().map(String::valueOf)
                .collect(java.util.stream.Collectors.joining());
        assertThat(all).doesNotContain(t);
        String streamed = sink.payloads.stream()
                .filter(p -> p instanceof java.util.Map<?, ?> m && m.containsKey("content"))
                .map(p -> String.valueOf(((java.util.Map<?, ?>) p).get("content")))
                .collect(java.util.stream.Collectors.joining());
        assertThat(streamed).contains("正常回答：").contains(ChatService.REFUSAL_ANSWER);
    }

    @Test
    @SuppressWarnings("unchecked")
    void streamTokenSplitPerCharacterNeverLeaks() {
        when(qaConfigService.effectiveFull(KB_ID)).thenReturn(cfg(true));
        stubRecall(List.of(hit(1, 11L, "制度.pdf", 3, "第一段原文")));
        when(qaUsageService.extract(any())).thenReturn(
                new QaUsageService.UsageSnapshot(1000, 10, 1010, 0, 0, "deepseek-flash"));
        when(qaUsageService.recordWithId(anyLong(), anyString(), anyLong(), any(), anyLong(), anyBoolean(), any()))
                .thenReturn(new QaUsageService.UsageRecord(
                        new QaUsageService.Cost(0, 1000, new BigDecimal("0.00005000"), "OFFPEAK"), 7L));
        String full = "正常回答：" + RefusalSignal.TOKEN;
        java.util.List<ChatClientResponse> chunks = new java.util.ArrayList<>();
        for (int i = 0; i < full.length(); i++) {
            chunks.add(response(full.substring(i, i + 1), 1000, 1, 0L));
        }
        doReturn(Flux.fromIterable(chunks)).when(service).callModelStream(eq(SESSION), anyString(), anyString());

        FakeSink sink = new FakeSink();
        service.streamAsk(KB_ID, "制度问题", sink);

        String all = sink.payloads.stream().map(String::valueOf)
                .collect(java.util.stream.Collectors.joining());
        assertThat(all).doesNotContain(RefusalSignal.TOKEN).doesNotContain("<<KB_NO_ANSWER");
        String streamed = sink.payloads.stream()
                .filter(p -> p instanceof java.util.Map<?, ?> m && m.containsKey("content"))
                .map(p -> String.valueOf(((java.util.Map<?, ?>) p).get("content")))
                .collect(java.util.stream.Collectors.joining());
        assertThat(streamed).contains("正常回答：").contains(ChatService.REFUSAL_ANSWER);
    }

    @Test
    @SuppressWarnings("unchecked")
    void streamTextContainingLoneLessThanIsFullyDelivered() {
        when(qaConfigService.effectiveFull(KB_ID)).thenReturn(cfg(true));
        stubRecall(List.of(hit(1, 11L, "制度.pdf", 3, "第一段原文")));
        when(qaUsageService.extract(any())).thenReturn(
                new QaUsageService.UsageSnapshot(1000, 10, 1010, 0, 0, "deepseek-flash"));
        when(qaUsageService.recordWithId(anyLong(), anyString(), anyLong(), any(), anyLong(), anyBoolean(), any()))
                .thenReturn(new QaUsageService.UsageRecord(
                        new QaUsageService.Cost(0, 1000, new BigDecimal("0.00005000"), "OFFPEAK"), 8L));
        doReturn(Flux.just(response("比较时 a <", 1000, 5, 0L), response(" b 成立", 1000, 10, 0L)))
                .when(service).callModelStream(eq(SESSION), anyString(), anyString());

        FakeSink sink = new FakeSink();
        service.streamAsk(KB_ID, "制度问题", sink);

        String streamed = sink.payloads.stream()
                .filter(p -> p instanceof java.util.Map<?, ?> m && m.containsKey("content"))
                .map(p -> String.valueOf(((java.util.Map<?, ?>) p).get("content")))
                .collect(java.util.stream.Collectors.joining());
        assertThat(streamed).isEqualTo("比较时 a < b 成立");
    }

    @Test
    @SuppressWarnings("unchecked")
    void refusalPathSendsMetaDeltaDoneWithoutCallingModel() {
        when(qaConfigService.effectiveFull(KB_ID)).thenReturn(cfg(true));
        stubRecall(List.of());

        FakeSink sink = new FakeSink();
        service.streamAsk(KB_ID, "完全无关的问题", sink);

        assertThat(sink.events).containsExactly("meta", "delta", "done");
        assertThat(sink.completed).isTrue();
        java.util.Map<String, Object> meta = (java.util.Map<String, Object>) sink.payload("meta");
        assertThat(meta.get("refusal")).isEqualTo(true);
        java.util.Map<String, Object> delta = (java.util.Map<String, Object>) sink.payload("delta");
        assertThat(delta.get("content")).isEqualTo(ChatService.REFUSAL_ANSWER);
        java.util.Map<String, Object> done = (java.util.Map<String, Object>) sink.payload("done");
        assertThat(done.get("refusal")).isEqualTo(true);
        assertThat(done.get("usage")).isNull();

        verify(service, never()).callModelStream(anyString(), anyString(), anyString());
        verify(sessionService, times(2)).appendMessage(eq(SESSION), any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void cancelDisposesUpstreamAndRecordsPartialUsageOnce() {
        when(qaConfigService.effectiveFull(KB_ID)).thenReturn(cfg(true));
        stubRecall(List.of(hit(1, 11L, "制度.pdf", 3, "第一段原文")));
        when(qaUsageService.extract(any())).thenReturn(
                new QaUsageService.UsageSnapshot(1000, 50, 1050, 0, 0, "deepseek-flash"));
        when(qaUsageService.recordWithId(anyLong(), anyString(), anyLong(), any(), anyLong(), anyBoolean(), any()))
                .thenReturn(new QaUsageService.UsageRecord(
                        new QaUsageService.Cost(0, 1000, new BigDecimal("0.00020000"), "OFFPEAK"), 2L));

        AtomicBoolean cancelled = new AtomicBoolean(false);
        Flux<ChatClientResponse> infinite = Flux.just(response("部分", 1000, 50, 0L))
                .concatWith(Flux.never())
                .doOnCancel(() -> cancelled.set(true));
        doReturn(infinite).when(service).callModelStream(eq(SESSION), anyString(), anyString());

        FakeSink sink = new FakeSink();
        service.streamAsk(KB_ID, "制度问题", sink);
        assertThat(sink.events).containsExactly("meta", "delta");

        sink.cancel();
        assertThat(cancelled.get()).as("取消时应 dispose 上游订阅并触发 doOnCancel").isTrue();
        ArgumentCaptor<QaUsageService.UsageSnapshot> snapCaptor =
                ArgumentCaptor.forClass(QaUsageService.UsageSnapshot.class);
        ArgumentCaptor<Boolean> partial = ArgumentCaptor.forClass(Boolean.class);
        verify(qaUsageService, times(1)).recordWithId(eq(KB_ID), eq(SESSION), eq(UID),
                snapCaptor.capture(), anyLong(), partial.capture(), any(LocalDateTime.class));
        assertThat(partial.getValue()).isTrue();
        // 已上报的非零 completion 必须原样落库，不能被估算顶掉
        assertThat(snapCaptor.getValue().completionTokens()).isEqualTo(50);
        assertThat(snapCaptor.getValue().totalTokens()).isEqualTo(1050);
        // S44：取消落“已停止”半条消息，且只 append 一次
        ArgumentCaptor<org.springframework.ai.chat.messages.Message> msg =
                ArgumentCaptor.forClass(org.springframework.ai.chat.messages.Message.class);
        verify(sessionService, times(1)).appendMessage(eq(SESSION), msg.capture());
        assertThat(String.valueOf(msg.getValue())).contains("部分").contains("已停止");
        // 取消后不再发 done（客户端 abort 连接已断，物理不可写）
        assertThat(sink.events).doesNotContain("done");
    }

    @Test
    void cancelWithZeroUsageSnapshotEstimatesPartialTokens() {
        when(qaConfigService.effectiveFull(KB_ID)).thenReturn(cfg(true));
        stubRecall(List.of(hit(1, 11L, "制度.pdf", 3, "第一段原文")));
        when(qaUsageService.extract(any())).thenReturn(
                new QaUsageService.UsageSnapshot(0, 0, 0, 0, 0, null));
        when(qaUsageService.recordWithId(anyLong(), anyString(), anyLong(), any(), anyLong(), anyBoolean(), any()))
                .thenReturn(new QaUsageService.UsageRecord(
                        new QaUsageService.Cost(0, 0, new BigDecimal("0.00000000"), "OFFPEAK"), 4L));
        Flux<ChatClientResponse> infinite = Flux.just(response("部分回答", 0, 0, 0L))
                .concatWith(Flux.never());
        doReturn(infinite).when(service).callModelStream(eq(SESSION), anyString(), anyString());

        FakeSink sink = new FakeSink();
        service.streamAsk(KB_ID, "制度问题", sink);
        sink.cancel();

        ArgumentCaptor<QaUsageService.UsageSnapshot> snapCaptor =
                ArgumentCaptor.forClass(QaUsageService.UsageSnapshot.class);
        ArgumentCaptor<Boolean> partial = ArgumentCaptor.forClass(Boolean.class);
        verify(qaUsageService, times(1)).recordWithId(eq(KB_ID), eq(SESSION), eq(UID),
                snapCaptor.capture(), anyLong(), partial.capture(), any(LocalDateTime.class));
        assertThat(partial.getValue()).isTrue();
        // 前置证据：确实收到过正文（否则 estimateTokens 对空串也返回 1，会假绿）
        assertThat(sink.events).contains("delta");
        // "部分回答" 4 字 → ceil(4/1.5)=3
        assertThat(snapCaptor.getValue().completionTokens()).isEqualTo(3);
        assertThat(snapCaptor.getValue().totalTokens())
                .isEqualTo(snapCaptor.getValue().promptTokens() + snapCaptor.getValue().completionTokens());
    }

    @Test
    void cancelInUndecidedModePersistsOnlyStoppedMarker() {
        when(qaConfigService.effectiveFull(KB_ID)).thenReturn(cfg(true));
        stubRecall(List.of(hit(1, 11L, "制度.pdf", 3, "第一段原文")));
        when(qaUsageService.extract(any())).thenReturn(null);
        String partialToken = RefusalSignal.TOKEN.substring(0, 6);
        Flux<ChatClientResponse> infinite = Flux.just(response(partialToken, 0, 0, 0L))
                .concatWith(Flux.never());
        doReturn(infinite).when(service).callModelStream(eq(SESSION), anyString(), anyString());

        FakeSink sink = new FakeSink();
        service.streamAsk(KB_ID, "制度问题", sink);
        sink.cancel();

        ArgumentCaptor<org.springframework.ai.chat.messages.Message> msg =
                ArgumentCaptor.forClass(org.springframework.ai.chat.messages.Message.class);
        verify(sessionService, times(1)).appendMessage(eq(SESSION), msg.capture());
        String persisted = String.valueOf(msg.getValue());
        assertThat(persisted).contains("已停止").doesNotContain(partialToken);
    }

    @Test
    void normalCompletionDoesNotAppendStoppedMessage() {
        when(qaConfigService.effectiveFull(KB_ID)).thenReturn(cfg(true));
        stubRecall(List.of(hit(1, 11L, "制度.pdf", 3, "第一段原文")));
        when(qaUsageService.extract(any())).thenReturn(
                new QaUsageService.UsageSnapshot(1000, 10, 1010, 0, 0, "deepseek-flash"));
        when(qaUsageService.recordWithId(anyLong(), anyString(), anyLong(), any(), anyLong(), anyBoolean(), any()))
                .thenReturn(new QaUsageService.UsageRecord(
                        new QaUsageService.Cost(0, 1000, new BigDecimal("0.00005000"), "OFFPEAK"), 3L));
        doReturn(Flux.just(response("正常回答", 1000, 10, 0L)))
                .when(service).callModelStream(eq(SESSION), anyString(), anyString());

        FakeSink sink = new FakeSink();
        service.streamAsk(KB_ID, "制度问题", sink);

        assertThat(sink.completed).isTrue();
        ArgumentCaptor<org.springframework.ai.chat.messages.Message> msg =
                ArgumentCaptor.forClass(org.springframework.ai.chat.messages.Message.class);
        verify(sessionService, never()).appendMessage(eq(SESSION), msg.capture());
    }

    @Test
    void modelErrorEmitsErrorEventAndRecordsPartial() {
        when(qaConfigService.effectiveFull(KB_ID)).thenReturn(cfg(true));
        stubRecall(List.of(hit(1, 11L, "制度.pdf", 3, "第一段原文")));
        doReturn(Flux.error(new RuntimeException("boom")))
                .when(service).callModelStream(eq(SESSION), anyString(), anyString());

        FakeSink sink = new FakeSink();
        service.streamAsk(KB_ID, "制度问题", sink);

        assertThat(sink.events).containsExactly("meta", "error");
        assertThat(sink.errored).isTrue();
        assertThat(sink.errorCode).isEqualTo(502);
        assertThat(sink.errorMessage).contains("对话模型暂时不可用");
        verify(qaUsageService, times(1)).recordWithId(eq(KB_ID), eq(SESSION), eq(UID), any(),
                anyLong(), eq(true), any(LocalDateTime.class));
    }

    @Test
    void blankQuestionRejectedSynchronously() {
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> service.streamAsk(KB_ID, "  ", new FakeSink()))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("请输入问题");
    }
}