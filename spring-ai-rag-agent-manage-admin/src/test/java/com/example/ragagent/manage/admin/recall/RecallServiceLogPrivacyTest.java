package com.example.ragagent.manage.admin.recall;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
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
 * 推送安全审查（customer content in logs）：召回日志**不得**落地用户问题内容。
 *
 * <p>覆盖两处：①子查询异常日志只记 `subIndex/subLen/reason(≤200)`，不含子查询原文；
 * ②表题守卫日志只记 `numberCount`，不含题号列表。断言同时看格式化消息与原始参数。</p>
 */
class RecallServiceLogPrivacyTest {

    private static final Long KB_ID = 1L;
    private static final String SECRET = "机密子查询片段XYZ";
    private static final String TWO_HOP = SECRET + "是什么；另一路子问题又是什么？";

    private VectorStore vectorStore;
    private JdbcTemplate jdbc;
    private RetrievalProperties props;
    private HybridRetrievalService hybrid;
    private RecallService service;
    private ListAppender<ILoggingEvent> appender;
    private Logger logger;

    @BeforeEach
    @SuppressWarnings("unchecked")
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
        RetrievalPolicyResolver policy = mock(RetrievalPolicyResolver.class);
        when(policy.resolve(any())).thenReturn(
                new RetrievalPolicyResolver.Policy(RetrievalProperties.Mode.VECTOR, false, false));
        SecurityContextHolder.getContext().setAuthentication(new TestingAuthenticationToken(
                1L, null, List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));
        when(kbMapper.selectById(KB_ID)).thenReturn(new KnowledgeBase());
        when(qaConfigService.effective(KB_ID)).thenReturn(new QaConfigService.Effective(5, 0.5));
        service = new RecallService(vectorStore, jdbc, kbMapper, qaConfigService, hybrid, props,
                rerank, rewrite, mock(QaTraceService.class), policy, new TableLookupRouter(props),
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

    private List<ILoggingEvent> eventsContaining(String needle) {
        List<ILoggingEvent> hits = new ArrayList<>();
        for (ILoggingEvent event : appender.list) {
            String formatted = event.getFormattedMessage();
            boolean inArgs = false;
            if (event.getArgumentArray() != null) {
                for (Object arg : event.getArgumentArray()) {
                    if (arg != null && String.valueOf(arg).contains(needle)) {
                        inArgs = true;
                        break;
                    }
                }
            }
            if ((formatted != null && formatted.contains(needle)) || inArgs) {
                hits.add(event);
            }
        }
        return hits;
    }

    @Test
    void subQueryExceptionLogNeverCarriesSubQueryText() {
        // 第一路（含机密片段）抛异常 → 回退原 query；日志里不得出现该片段
        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenAnswer(inv -> {
            SearchRequest request = inv.getArgument(0);
            String query = request.getQuery() == null ? "" : request.getQuery();
            // 只让「不含结尾问号」的第一路子句抛（原 query 以「？」结尾 → 回退路径仍可命中）
            if (query.contains(SECRET) && !query.endsWith("？")) {
                // 关键：异常消息里**真的带上**子查询原文 + 换行（模拟 "search failed for query=..."）
                throw new IllegalStateException(
                        "search failed for query=" + query + "\nFAKE 2026-01-01 ERROR injected\r"
                                + "x".repeat(300));
            }
            return List.of(Document.builder().id("11").text("向量文本").score(0.8).build());
        });

        service.recall(KB_ID, TWO_HOP, null, null);

        assertThat(eventsContaining(SECRET)).as("日志不得包含子查询原文").isEmpty();

        assertThat(warnLineBreaks()).as("日志不得含换行/回车").isEmpty();

        ILoggingEvent warn = appender.list.stream()
                .filter(e -> e.getLevel() == Level.WARN
                        && e.getFormattedMessage().contains("子查询检索异常"))
                .findFirst()
                .orElseThrow(() -> new AssertionError("未捕获到子查询异常日志"));
        String message = warn.getFormattedMessage();
        assertThat(message).contains("subIndex=0").contains("subLen=");
        assertThat(message).doesNotContain("sub=");
        // reason 有界：整行长度里 reason 部分 ≤ 200（整行含固定前缀也远小于 300）
        assertThat(message.length()).isLessThan(400);
        assertThat(message).doesNotContain("x".repeat(201));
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
        assertThat(message).contains("numberCount=1");
        assertThat(message).doesNotContain("numbers=").doesNotContain("99");
        assertThat(eventsContaining("99")).as("题号原文不得进日志").isEmpty();
    }

    /** 捕获到的日志里出现的换行/回车（应为空）。 */
    private List<String> warnLineBreaks() {
        List<String> hits = new ArrayList<>();
        for (ILoggingEvent event : appender.list) {
            String message = event.getFormattedMessage();
            if (message != null && (message.contains("\n") || message.contains("\r"))) {
                hits.add(message);
            }
        }
        return hits;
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