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
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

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
 * B1-A 路由与回退：只在命中题改走 hybrid，并保证 hybrid 异常/空/全 stale 一律回退 vector（不 500）。
 *
 * <p>纯 Mockito，不起 Spring 上下文；路由用真实 {@link TableLookupRouter}（正则即被测规则）。</p>
 */
class RecallServiceTableRouteTest {

    private static final Long KB_ID = 1L;
    private static final String TABLE_Q = "《Attitudes to language》第 9 题选词填空的答案字母是什么？";
    private static final String PLAIN_Q = "珀金几岁进入皇家化学学院？";

    private VectorStore vectorStore;
    private JdbcTemplate jdbc;
    private QaConfigService qaConfigService;
    private HybridRetrievalService hybridRetrievalService;
    private RetrievalProperties props;
    private RerankService rerankService;
    private QueryRewriteService queryRewriteService;
    private RetrievalPolicyResolver policyResolver;
    private TableLookupRouter router;
    private RecallService service;

    @BeforeEach
    void setUp() {
        vectorStore = mock(VectorStore.class);
        jdbc = mock(JdbcTemplate.class);
        KnowledgeBaseMapper kbMapper = mock(KnowledgeBaseMapper.class);
        qaConfigService = mock(QaConfigService.class);
        hybridRetrievalService = mock(HybridRetrievalService.class);
        props = new RetrievalProperties();
        props.getTableRoute().setEnabled(true);
        props.getRerank().setEnabled(false);
        props.getQueryRewrite().setEnabled(false);
        rerankService = mock(RerankService.class);
        when(rerankService.isEnabled()).thenReturn(false);
        queryRewriteService = mock(QueryRewriteService.class);
        when(queryRewriteService.rewrite(anyString(), anyBoolean()))
                .thenAnswer(inv -> inv.getArgument(0));
        policyResolver = mock(RetrievalPolicyResolver.class);
        router = new TableLookupRouter(props);

        SecurityContextHolder.getContext().setAuthentication(new TestingAuthenticationToken(
                1L, null, List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));
        when(kbMapper.selectById(KB_ID)).thenReturn(new KnowledgeBase());
        when(qaConfigService.effective(KB_ID)).thenReturn(new QaConfigService.Effective(5, 0.5));
        QaTraceService qaTraceService = mock(QaTraceService.class);
        service = new RecallService(vectorStore, jdbc, kbMapper, qaConfigService,
                hybridRetrievalService, props, rerankService, queryRewriteService,
                qaTraceService, policyResolver, router,
                new MultiHopDecomposer(props), new AdjacentContextAssembler(jdbc, props));
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    private void policy(RetrievalProperties.Mode mode) {
        when(policyResolver.resolve(any())).thenReturn(
                new RetrievalPolicyResolver.Policy(mode, props.getRerank().isEnabled(),
                        props.getQueryRewrite().isEnabled()));
    }

    private void stubVector(Long... ids) {
        List<Document> docs = new ArrayList<>();
        for (int i = 0; i < ids.length; i++) {
            docs.add(Document.builder().id(String.valueOf(ids[i])).text("向量文本")
                    .score(0.9 - i * 0.1).build());
        }
        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenReturn(docs);
    }

    private void stubHybrid(Long... ids) {
        List<HybridRetrievalService.HybridHit> hits = new ArrayList<>();
        for (int i = 0; i < ids.length; i++) {
            hits.add(new HybridRetrievalService.HybridHit(ids[i], 0.03 - i * 0.001,
                    0.8 - i * 0.1, 1.2, "hybrid"));
        }
        when(hybridRetrievalService.search(anyLong(), anyString(), anyInt(), anyDouble()))
                .thenReturn(hits);
    }

    /** DB 联查桩：只有 existsIds 能查到（其余=已删残留）；内容带题号证据（第 9 题 / | 9 |）。 */
    private void stubDbRows(Long... existsIds) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Long id : existsIds) {
            rows.add(Map.of("id", id, "doc_id", 100L, "seq", id.intValue(),
                    "content", "| 9 | B | 第 9 题 库内权威内容" + id, "filename", "doc.pdf"));
        }
        when(jdbc.queryForList(anyString(), any(Object[].class))).thenReturn(rows);
    }

    @Test
    void tableQuestionIsRoutedToHybridEvenWhenKbModeIsVector() {
        policy(RetrievalProperties.Mode.VECTOR);
        stubHybrid(21L);
        stubDbRows(21L);

        RecallResult result = service.recall(KB_ID, TABLE_Q, null, null);

        verify(hybridRetrievalService).search(anyLong(), anyString(), anyInt(), anyDouble());
        assertThat(result.tableRouteApplied()).isTrue();
        assertThat(result.tableRouteFallback()).isFalse();
        assertThat(result.retrievalMode()).isEqualTo("HYBRID");
        assertThat(result.hits()).hasSize(1);
        assertThat(result.hits().get(0).chunkId()).isEqualTo(21L);
        // 表题同时关掉 rerank/rewrite：不许出现 rerankedCount>0 或改写结果
        assertThat(result.rerankedCount()).isZero();
        assertThat(result.rerankApplied()).isFalse();
        assertThat(result.queryRewriteApplied()).isFalse();
        assertThat(result.effectiveQuery()).isEqualTo(TABLE_Q);
    }

    @Test
    void plainQuestionKeepsOriginalVectorPathAndNeverCallsHybrid() {
        policy(RetrievalProperties.Mode.VECTOR);
        stubVector(11L);
        stubDbRows(11L);

        RecallResult result = service.recall(KB_ID, PLAIN_Q, null, null);

        verifyNoInteractions(hybridRetrievalService);
        assertThat(result.tableRouteApplied()).isFalse();
        assertThat(result.tableRouteFallback()).isFalse();
        assertThat(result.retrievalMode()).isEqualTo("VECTOR");
    }

    @Test
    void routedQuestionFallsBackToVectorWhenHybridThrows() {
        policy(RetrievalProperties.Mode.VECTOR);
        when(hybridRetrievalService.search(anyLong(), anyString(), anyInt(), anyDouble()))
                .thenThrow(new IllegalStateException("v2 collection missing"));
        stubVector(11L);
        stubDbRows(11L);

        RecallResult result = service.recall(KB_ID, TABLE_Q, null, null);

        assertThat(result.tableRouteApplied()).isTrue();
        assertThat(result.tableRouteFallback()).isTrue();
        assertThat(result.retrievalMode()).isEqualTo("VECTOR");
        assertThat(result.hits()).hasSize(1);
        verify(vectorStore).similaritySearch(any(SearchRequest.class));
    }

    @Test
    void routedQuestionFallsBackToVectorWhenHybridReturnsEmpty() {
        policy(RetrievalProperties.Mode.VECTOR);
        stubHybrid();
        stubVector(11L);
        stubDbRows(11L);

        RecallResult result = service.recall(KB_ID, TABLE_Q, null, null);

        assertThat(result.tableRouteFallback()).isTrue();
        assertThat(result.hits()).hasSize(1);
        verify(vectorStore).similaritySearch(any(SearchRequest.class));
    }

    @Test
    void routedQuestionFallsBackToVectorWhenEveryHybridHitIsStale() {
        policy(RetrievalProperties.Mode.VECTOR);
        stubHybrid(91L, 92L); // 两条都已从库中删除（向量残留）
        stubVector(11L);
        // 第一次联查（hybrid 命中）全部查不到；第二次（vector 命中）能查到
        when(jdbc.queryForList(anyString(), any(Object[].class)))
                .thenReturn(List.of())
                .thenReturn(List.of(Map.of("id", 11L, "doc_id", 100L, "seq", 1,
                        "content", "| 9 | B | 第 9 题 库内权威内容11", "filename", "doc.pdf")));

        RecallResult result = service.recall(KB_ID, TABLE_Q, null, null);

        assertThat(result.tableRouteFallback()).isTrue();
        assertThat(result.hits()).hasSize(1);
        assertThat(result.hits().get(0).chunkId()).isEqualTo(11L);
    }

    @Test
    void nonRoutedHybridEmptyStillReturnsEmptyWithoutVectorFallback() {
        // 非路由题保持既有语义（S8/F3）：KB 配 hybrid 且两路皆空 ⇒ 空结果、记真实模式 HYBRID、
// 不回退；因为「没命中」不等于「降级」
        policy(RetrievalProperties.Mode.HYBRID);
        stubHybrid();

        RecallResult result = service.recall(KB_ID, PLAIN_Q, null, null);

        assertThat(result.tableRouteApplied()).isFalse();
        assertThat(result.tableRouteFallback()).isFalse();
        assertThat(result.hits()).isEmpty();
        assertThat(result.retrievalMode()).isEqualTo("HYBRID");
        assertThat(result.modeDegraded()).isFalse();
        verify(vectorStore, never()).similaritySearch(any(SearchRequest.class));
    }

    @Test
    void routeSwitchOffRestoresPureVectorBehaviour() {
        props.getTableRoute().setEnabled(false);
        policy(RetrievalProperties.Mode.VECTOR);
        stubVector(11L);
        stubDbRows(11L);

        RecallResult result = service.recall(KB_ID, TABLE_Q, null, null);

        verify(hybridRetrievalService, never()).search(anyLong(), anyString(), anyInt(), anyDouble());
        assertThat(result.tableRouteApplied()).isFalse();
        assertThat(result.retrievalMode()).isEqualTo("VECTOR");
    }

    @Test
    void numberedQuestionWithoutAnyNumberEvidenceIsClearedInsteadOfFakingHit() {
        // 深审 P2：BM25 不受 threshold 限制 ⇒「第 99 题答案」会返回命中；守卫必须清空（不回 vector）
        policy(RetrievalProperties.Mode.VECTOR);
        stubHybrid(31L, 32L);
        stubDbRows(31L, 32L); // 内容里既无“第 99 题”也无独立 99

        RecallResult result = service.recall(KB_ID, "这本习题集第 99 题的答案是什么？", null, null);

        assertThat(result.hits()).as("无题号证据必须拒答（空命中）").isEmpty();
        assertThat(result.tableRouteApplied()).isTrue();
        assertThat(result.tableRouteFallback()).as("守卫清空不算回退").isFalse();
        verify(vectorStore, never()).similaritySearch(any(SearchRequest.class));
    }

    @Test
    void numberedQuestionWithNumberEvidenceKeepsHits() {
        // 反向：真实表行里有题号（| 9 |）就不能被误杀，否则表题 4/4 会掉
        policy(RetrievalProperties.Mode.VECTOR);
        stubHybrid(41L);
        when(jdbc.queryForList(anyString(), any(Object[].class))).thenReturn(List.of(
                Map.of("id", 41L, "doc_id", 100L, "seq", 1,
                        "content", "| 9 | C | 选词填空 |", "filename", "doc.pdf")));

        RecallResult result = service.recall(KB_ID, TABLE_Q, null, null);

        assertThat(result.hits()).hasSize(1);
        assertThat(result.hits().get(0).chunkId()).isEqualTo(41L);
    }

    @Test
    void chineseQuestionNumberIsMatchedByGuard() {
        policy(RetrievalProperties.Mode.VECTOR);
        stubHybrid(51L);
        when(jdbc.queryForList(anyString(), any(Object[].class))).thenReturn(List.of(
                Map.of("id", 51L, "doc_id", 100L, "seq", 1,
                        "content", "笔记：第 12 题答案是 B（配对题）", "filename", "doc.pdf")));

        RecallResult result = service.recall(KB_ID, "第十二题的配对答案是什么？", null, null);

        assertThat(result.hits()).as("中文题号 十二 → 12，能命中证据").hasSize(1);
    }

    @Test
    void oversizedQuestionNumberRefusesInsteadOfFailing() {
        // P1：题号溢出不得 500；解析不出题号 ⇒ 无证据 ⇒ 拒答（hits 空、不回 vector）
        policy(RetrievalProperties.Mode.VECTOR);
        stubHybrid(61L);
        stubDbRows(61L);

        RecallResult result = service.recall(KB_ID, "第 999999999999 题的答案是什么？", null, null);

        assertThat(result.hits()).isEmpty();
        assertThat(result.tableRouteApplied()).isTrue();
        assertThat(result.tableRouteFallback()).isFalse();
        verify(vectorStore, never()).similaritySearch(any(SearchRequest.class));
    }

    @Test
    void pageNumberPriceAndIsbnAreNotEvidence() {
        policy(RetrievalProperties.Mode.VECTOR);
        for (String content : List.of("本页为第 99 页 版权所有", "价格 99 元 一套", "ISBN 978-99-1234 精装")) {
            stubHybrid(71L);
            when(jdbc.queryForList(anyString(), any(Object[].class))).thenReturn(List.of(
                    Map.of("id", 71L, "doc_id", 100L, "seq", 1, "content", content,
                            "filename", "doc.pdf")));

            RecallResult result = service.recall(KB_ID, "第 99 题的答案是什么？", null, null);

            assertThat(result.hits()).as("证据伪阳性必须拒答：" + content).isEmpty();
        }
    }

    @Test
    void sectionNumberOnlyContentIsNotEvidence() {
        // P3-1 端到端：命中内容只有章节号「1.1 安装步骤」→ 不是「第 1 题」的证据 → 拒答
        policy(RetrievalProperties.Mode.VECTOR);
        stubHybrid(106L);
        when(jdbc.queryForList(anyString(), any(Object[].class))).thenReturn(List.of(
                Map.of("id", 106L, "doc_id", 100L, "seq", 1,
                        "content", "1.1 安装步骤\n先装依赖再启动", "filename", "doc.pdf")));

        RecallResult result = service.recall(KB_ID, "第 1 题的答案是什么？", null, null);

        assertThat(result.hits()).as("章节号不是题号证据 → 拒答").isEmpty();
        assertThat(result.tableRouteFallback()).isFalse();
        verify(vectorStore, never()).similaritySearch(any(SearchRequest.class));
    }

    @Test
    void compoundQuestionPassesWhenAnyAskedNumberIsEvidenced() {
        // P2-2：「第 4、5 题」命中的行只含 4. 也算回答（部分命中即可）
        policy(RetrievalProperties.Mode.VECTOR);
        stubHybrid(81L);
        when(jdbc.queryForList(anyString(), any(Object[].class))).thenReturn(List.of(
                Map.of("id", 81L, "doc_id", 100L, "seq", 1,
                        "content", "4. 配对题答案：C", "filename", "doc.pdf")));

        RecallResult result = service.recall(KB_ID, "第 4、5 题的答案分别是什么？", null, null);

        assertThat(result.tableRouteApplied()).isTrue();
        assertThat(result.hits()).hasSize(1);
    }

    @Test
    void compoundQuestionRefusesWhenNoAskedNumberAppears() {
        policy(RetrievalProperties.Mode.VECTOR);
        stubHybrid(91L);
        when(jdbc.queryForList(anyString(), any(Object[].class))).thenReturn(List.of(
                Map.of("id", 91L, "doc_id", 100L, "seq", 1,
                        "content", "7. 配对题答案：C", "filename", "doc.pdf")));

        RecallResult result = service.recall(KB_ID, "第 4、5 题的答案分别是什么？", null, null);

        assertThat(result.hits()).as("只含 7 → 4/5 都无证据 → 拒答").isEmpty();
    }

    @Test
    void lonePageNumberLineIsNotEvidenceButDottedLineIs() {
        // delta 复审 P2：只有一页「99」（页码行）→ 拒答；含「99.」→ 有证据
        policy(RetrievalProperties.Mode.VECTOR);
        stubHybrid(101L);
        when(jdbc.queryForList(anyString(), any(Object[].class))).thenReturn(List.of(
                Map.of("id", 101L, "doc_id", 100L, "seq", 1,
                        "content", "第 3 页\n99\n第 5 页", "filename", "doc.pdf")));

        RecallResult pageOnly = service.recall(KB_ID, "第 99 题的答案是什么？", null, null);
        assertThat(pageOnly.hits()).as("页码行不是题号证据 → 拒答").isEmpty();

        stubHybrid(102L);
        when(jdbc.queryForList(anyString(), any(Object[].class))).thenReturn(List.of(
                Map.of("id", 102L, "doc_id", 100L, "seq", 1,
                        "content", "99. 配对题答案：C", "filename", "doc.pdf")));

        RecallResult dotted = service.recall(KB_ID, "第 99 题的答案是什么？", null, null);
        assertThat(dotted.hits()).as("「99.」是题行证据").hasSize(1);
    }

    @Test
    void routedQuestionKeepsThresholdAndTopNFromKbConfig() {
        policy(RetrievalProperties.Mode.VECTOR);
        stubHybrid(21L);
        stubDbRows(21L);

        RecallResult result = service.recall(KB_ID, TABLE_Q, null, null);

        assertThat(result.topN()).isEqualTo(5);
        assertThat(result.threshold()).isEqualTo(0.5);
        verify(hybridRetrievalService).search(eq(KB_ID), eq(TABLE_Q), anyInt(), eq(0.5));
    }
}