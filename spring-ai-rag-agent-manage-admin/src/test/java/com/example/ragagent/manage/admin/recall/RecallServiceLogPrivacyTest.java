package com.example.ragagent.manage.admin.recall;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

import com.example.ragagent.manage.admin.common.BizException;
import com.example.ragagent.manage.admin.common.LogSafe;
import com.example.ragagent.manage.admin.eval.QaTraceService;
import com.example.ragagent.manage.admin.knowledge.KnowledgeBaseMapper;
import com.example.ragagent.manage.admin.knowledge.QaConfigService;
import com.example.ragagent.manage.admin.knowledge.entity.KnowledgeBase;
import com.example.ragagent.manage.admin.recall.dto.RecallResult;
import com.example.ragagent.manage.admin.retrieval.HybridRetrievalService;
import com.example.ragagent.manage.admin.retrieval.MultiHopDecomposer;
import com.example.ragagent.manage.admin.retrieval.QueryRewriteService;
import com.example.ragagent.manage.admin.retrieval.RerankService;
import com.example.ragagent.manage.admin.retrieval.RetrievalPolicyResolver;
import com.example.ragagent.manage.admin.retrieval.RetrievalProperties;
import com.example.ragagent.manage.admin.retrieval.TableLookupRouter;

/**
 * 召回日志：四个降级/回退 catch 只记**稳定原因码 + 异常类名**，上游消息（可能夹带用户查询的
 * 明文/URL 编码/JSON 转义）一律不落盘。
 */
class RecallServiceLogPrivacyTest {

    private static final Long KB_ID = 1L;
    private static final String SECRET = "机密子查询片段XYZ";
    private static final String TWO_HOP = SECRET + "是什么；另一路子问题又是什么？";

    private VectorStore vectorStore;
    private JdbcTemplate jdbc;
    private RetrievalProperties props;
    private HybridRetrievalService hybrid;
    private QaTraceService qaTraceService;
    private RetrievalPolicyResolver policyResolver;
    private RecallService service;
    private ListAppender<ILoggingEvent> appender;
    private Logger logger;

    @BeforeEach
    void setUp() {
        vectorStore = mock(VectorStore.class);
        jdbc = mock(JdbcTemplate.class);
        KnowledgeBaseMapper kbMapper = mock(KnowledgeBaseMapper.class);
        QaConfigService qaConfigService = mock(QaConfigService.class);
        hybrid = mock(HybridRetrievalService.class);
        props = new RetrievalProperties();
        props.getMultihop().setEnabled(true);
        RerankService rerank = mock(RerankService.class);
        when(rerank.isEnabled()).thenReturn(false);
        QueryRewriteService rewrite = mock(QueryRewriteService.class);
        when(rewrite.rewrite(anyString(), anyBoolean())).thenAnswer(inv -> inv.getArgument(0));
        policyResolver = mock(RetrievalPolicyResolver.class);
        when(policyResolver.resolve(any())).thenReturn(
                new RetrievalPolicyResolver.Policy(RetrievalProperties.Mode.VECTOR, false, false));
        qaTraceService = mock(QaTraceService.class);
        SecurityContextHolder.getContext().setAuthentication(new TestingAuthenticationToken(
                1L, null, List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));
        when(kbMapper.selectById(KB_ID)).thenReturn(new KnowledgeBase());
        when(qaConfigService.effective(KB_ID)).thenReturn(new QaConfigService.Effective(5, 0.5));
        service = new RecallService(vectorStore, jdbc, kbMapper, qaConfigService, hybrid, props,
                rerank, rewrite, qaTraceService, policyResolver, new TableLookupRouter(props),
                new MultiHopDecomposer(props), new AdjacentContextAssembler(jdbc, props));

        logger = (Logger) LoggerFactory.getLogger(RecallService.class);
        appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
    }

    @AfterEach
    void tearDown() {
        if (logger != null && appender != null) {
            logger.detachAppender(appender);
        }
        SecurityContextHolder.clearContext();
    }

    /** 捕获含某稳定码的 WARN/ERROR，并统一断言“不含 message 任何内容”。 */
    private String logWithCode(String code, Level level) {
        ILoggingEvent event = appender.list.stream()
                .filter(e -> e.getLevel() == level && e.getFormattedMessage().contains(code))
                .findFirst()
                .orElseThrow(() -> new AssertionError("未捕获到含 " + code + " 的日志"));
        String message = event.getFormattedMessage();
        assertThat(message).doesNotContain(SECRET).doesNotContain("\u673a")
                .doesNotContain("%E6%9C%BA").doesNotContain("FAKE").doesNotContain("\n");
        return message;
    }

    @Test
    void subQueryFailureLogsStableCodeOnly() {
        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenAnswer(inv -> {
            SearchRequest request = inv.getArgument(0);
            String query = request.getQuery() == null ? "" : request.getQuery();
            if (query.contains(SECRET) && !query.endsWith("？")) {
                throw new IllegalStateException("search failed for query=" + query
                        + "\nFAKE 2026-01-01 ERROR injected");
            }
            return List.of(Document.builder().id("11").text("向量文本").score(0.8).build());
        });

        service.recall(KB_ID, TWO_HOP, null, null);

        String message = logWithCode(LogSafe.SUB_QUERY_FAILED, Level.WARN);
        assertThat(message).contains("subIndex=").contains("subLen=")
                .contains("sub_query_failed:");
    }

    @Test
    void hybridFailureLogsStableCodeOnly() {
        when(policyResolver.resolve(any())).thenReturn(
                new RetrievalPolicyResolver.Policy(RetrievalProperties.Mode.HYBRID, false, false));
        when(hybrid.search(anyLong(), anyString(), anyInt(), anyDouble()))
                .thenThrow(new IllegalStateException("hybrid failed for query=" + SECRET));
        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenReturn(
                List.of(Document.builder().id("11").text("向量文本").score(0.8).build()));
        stubRows(Map.of(11, "库内正文"));

        service.recall(KB_ID, "珀金几岁进入皇家化学学院？", null, null);

        assertThat(logWithCode(LogSafe.HYBRID_UNAVAILABLE, Level.WARN))
                .contains("hybrid_unavailable:IllegalStateException");
    }

    @Test
    void vectorSearchFailureLogsStableCodeOnly() {
        when(vectorStore.similaritySearch(any(SearchRequest.class)))
                .thenThrow(new IllegalStateException("vector failed for query=" + SECRET));

        assertThatThrownBy(() -> service.recall(KB_ID, "珀金几岁进入皇家化学学院？", null, null))
                .isInstanceOf(BizException.class);

        assertThat(logWithCode(LogSafe.VECTOR_SEARCH_FAILED, Level.ERROR))
                .contains("vector_search_failed:IllegalStateException");
    }

    @Test
    void traceWriteFailureLogsStableCodeOnly() {
        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenReturn(
                List.of(Document.builder().id("11").text("向量文本").score(0.8).build()));
        stubRows(Map.of(11, "库内正文"));
        when(qaTraceService.record(any())).thenThrow(
                new IllegalStateException("trace failed for query=" + SECRET));

        service.recall(KB_ID, "珀金几岁进入皇家化学学院？", null, null);

        assertThat(logWithCode(LogSafe.TRACE_WRITE_FAILED, Level.WARN))
                .contains("trace_write_failed:IllegalStateException");
    }

    @Test
    void guardLogOnlyCarriesNumberCount() {
        props.getTableRoute().setEnabled(true);
        when(hybrid.search(anyLong(), anyString(), anyInt(), anyDouble())).thenAnswer(inv ->
                List.of(new HybridRetrievalService.HybridHit(31L, 0.03, 0.9, 1.2, "hybrid")));
        stubRows(Map.of(31, "与题号无关的正文内容"));

        RecallResult result = service.recall(KB_ID, "第 99 题的答案是什么？", null, null);

        assertThat(result.hits()).isEmpty();
        ILoggingEvent guard = appender.list.stream()
                .filter(e -> e.getLevel() == Level.WARN
                        && e.getFormattedMessage().contains("guard=no-question-number"))
                .findFirst()
                .orElseThrow(() -> new AssertionError("未捕获到守卫日志"));
        String message = guard.getFormattedMessage();
        assertThat(message).contains("numberCount=1").doesNotContain("numbers=").doesNotContain("99");
    }

    private void stubRows(Map<Integer, String> rows) {
        List<Map<String, Object>> list = new ArrayList<>();
        for (Map.Entry<Integer, String> entry : rows.entrySet()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", (long) entry.getKey());
            row.put("doc_id", 100L);
            row.put("seq", entry.getKey());
            row.put("content", entry.getValue());
            row.put("source_ref", "第1页");
            row.put("filename", "doc.pdf");
            list.add(row);
        }
        when(jdbc.queryForList(anyString(), any(Object[].class))).thenReturn(list);
    }
}
