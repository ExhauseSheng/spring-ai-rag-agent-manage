package com.example.ragagent.manage.admin.recall;

import static org.assertj.core.api.Assertions.assertThat;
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
 * B1-B 分解主链：全路有命中 → 配额合并；异常/部分空 → 回原 query；全空 → 拒答；子路仍走 A 的
 * table-route + 守卫；context 开启后 hit 带 ±3 邻接文本。
 */
class RecallServiceMultiHopTest {

    private static final Long KB_ID = 1L;
    /** 分号两句，各 ≥8 字且互不包含 → 必拆成 2 路。 */
    private static final String TWO_HOP = "SETI 扫描外星信号使用的射电频段是多少；金星凌日观测把日地距离定为多少公里？";

    private VectorStore vectorStore;
    private JdbcTemplate jdbc;
    private QaConfigService qaConfigService;
    private HybridRetrievalService hybridRetrievalService;
    private RetrievalProperties props;
    private RerankService rerankService;
    private QueryRewriteService queryRewriteService;
    private RetrievalPolicyResolver policyResolver;
    private RecallService service;

    @BeforeEach
    void setUp() {
        vectorStore = mock(VectorStore.class);
        jdbc = mock(JdbcTemplate.class);
        KnowledgeBaseMapper kbMapper = mock(KnowledgeBaseMapper.class);
        qaConfigService = mock(QaConfigService.class);
        hybridRetrievalService = mock(HybridRetrievalService.class);
        props = new RetrievalProperties();
        props.getMultihop().setEnabled(true);
        props.getRerank().setEnabled(false);
        props.getQueryRewrite().setEnabled(false);
        rerankService = mock(RerankService.class);
        when(rerankService.isEnabled()).thenReturn(false);
        queryRewriteService = mock(QueryRewriteService.class);
        when(queryRewriteService.rewrite(anyString(), anyBoolean())).thenAnswer(inv -> inv.getArgument(0));
        policyResolver = mock(RetrievalPolicyResolver.class);
        when(policyResolver.resolve(any())).thenReturn(
                new RetrievalPolicyResolver.Policy(RetrievalProperties.Mode.VECTOR, false, false));

        SecurityContextHolder.getContext().setAuthentication(new TestingAuthenticationToken(
                1L, null, List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));
        when(kbMapper.selectById(KB_ID)).thenReturn(new KnowledgeBase());
        when(qaConfigService.effective(KB_ID)).thenReturn(new QaConfigService.Effective(5, 0.5));
        QaTraceService qaTraceService = mock(QaTraceService.class);
        service = new RecallService(vectorStore, jdbc, kbMapper, qaConfigService,
                hybridRetrievalService, props, rerankService, queryRewriteService,
                qaTraceService, policyResolver, new TableLookupRouter(props),
                new MultiHopDecomposer(props), new AdjacentContextAssembler(jdbc, props));
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    /** 按 query 决定命中哪个 chunk（用于制造「两路各有命中/某路空」）。 */
    private void stubVectorByQuery(String marker, Long chunkId) {
        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenAnswer(inv -> {
            SearchRequest request = inv.getArgument(0);
            if (request.getQuery() != null && request.getQuery().contains(marker) && chunkId != null) {
                return List.of(Document.builder().id(String.valueOf(chunkId)).text("向量文本").score(0.8).build());
            }
            return List.of();
        });
    }

    private void stubRows(long docId, Map<Integer, String> rows) {
        List<Map<String, Object>> list = new ArrayList<>();
        for (Map.Entry<Integer, String> entry : rows.entrySet()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", (long) entry.getKey());
            row.put("doc_id", docId);
            row.put("seq", entry.getKey());
            row.put("content", entry.getValue());
            row.put("source_ref", "第" + entry.getKey() + "页");
            row.put("filename", "doc.pdf");
            list.add(row);
        }
        when(jdbc.queryForList(anyString(), any(Object[].class))).thenReturn(list);
    }

    @Test
    void bothSubQueriesHitAndAreQuotaMerged() {
        // 两路各自命中不同 chunk
        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenAnswer(inv -> {
            SearchRequest request = inv.getArgument(0);
            String query = request.getQuery() == null ? "" : request.getQuery();
            long id = query.contains("射电频段") ? 11L : 12L;
            return List.of(Document.builder().id(String.valueOf(id)).text("向量文本").score(0.8).build());
        });
        stubRows(100L, Map.of(11, "射电频段 1420 MHz", 12, "日地距离 1.5 亿公里"));

        RecallResult result = service.recall(KB_ID, TWO_HOP, null, null);

        assertThat(result.decomposed()).isTrue();
        assertThat(result.subQueryCount()).isEqualTo(2);
        assertThat(result.mergeStrategy()).isEqualTo("quota");
        assertThat(result.decompFallback()).isNull();
        assertThat(result.hits()).hasSize(2);
        assertThat(result.hits()).extracting(RecallResult.Hit::subQueryIndex)
                .containsExactlyInAnyOrder(0, 1);
    }

    @Test
    void partialEmptyFallsBackToOriginalQuery() {
        // 第二路永远空 → 回原 query；原 query 命中 11
        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenAnswer(inv -> {
            SearchRequest request = inv.getArgument(0);
            String query = request.getQuery() == null ? "" : request.getQuery();
            if (query.contains("射电频段") || query.startsWith("SETI")) {
                return List.of(Document.builder().id("11").text("向量文本").score(0.8).build());
            }
            return List.of();
        });
        stubRows(100L, Map.of(11, "射电频段 1420 MHz"));

        RecallResult result = service.recall(KB_ID, TWO_HOP, null, null);

        assertThat(result.decomposed()).isFalse();
        assertThat(result.decompFallback()).isEqualTo("partial");
        assertThat(result.subQueryCount()).isEqualTo(2);
        assertThat(result.hits()).hasSize(1);
    }

    @Test
    void subQueryExceptionFallsBackToOriginalQuery() {
        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenAnswer(inv -> {
            SearchRequest request = inv.getArgument(0);
            String query = request.getQuery() == null ? "" : request.getQuery();
            // 第二个子句（以「金星」开头）才抛；原 query 以「SETI」开头 → 回退路径仍可命中
            if (query.startsWith("金星")) {
                throw new IllegalStateException("milvus down");
            }
            return List.of(Document.builder().id(query.startsWith("SETI") ? "11" : "12")
                    .text("向量文本").score(0.8).build());
        });
        stubRows(100L, Map.of(11, "甲内容足够长用于展示", 12, "乙内容足够长用于展示"));

        RecallResult result = service.recall(KB_ID, TWO_HOP, null, null);

        assertThat(result.decompFallback()).isEqualTo("exception");
        assertThat(result.hits()).hasSize(1);
    }

    @Test
    void allSubQueriesEmptyYieldsRefusalWithoutOriginalFallback() {
        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenReturn(List.of());

        RecallResult result = service.recall(KB_ID, TWO_HOP, null, null);

        assertThat(result.hits()).isEmpty();
        assertThat(result.decomposed()).isTrue();
        assertThat(result.decompFallback()).isEqualTo("all-empty");
    }

    @Test
    void tableRouteStillAppliesInsideSubQueries() {
        props.getTableRoute().setEnabled(true);
        // 两个子问题各自命中 A 的表题路由（第N题 + 答案），子路走 hybrid 且过题号守卫
        when(hybridRetrievalService.search(anyLong(), anyString(), anyInt(), anyDouble()))
                .thenAnswer(inv -> {
                    String query = inv.getArgument(1);
                    long id = query.contains("第 4 题") ? 41L : 42L;
                    return List.of(new HybridRetrievalService.HybridHit(id, 0.03, 0.9, 1.2, "hybrid"));
                });
        stubRows(100L, Map.of(41, "| 4 | B | 第 4 题 答案", 42, "| 5 | C | 第 5 题 答案"));

        RecallResult result = service.recall(KB_ID, "第 4 题的答案是什么；第 5 题的答案是什么？", null, null);

        assertThat(result.decomposed()).isTrue();
        assertThat(result.tableRouteApplied()).isTrue();
        assertThat(result.retrievalMode()).isEqualTo("HYBRID");
        assertThat(result.hits()).hasSize(2);
    }

    @Test
    void originalPathAlsoJoinsTheMergeAndKeepsItsSeats() {
        // 必修 1：已分解题也会跑一次原 query，并把原路径作为一路参与合并
        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenAnswer(inv -> {
            SearchRequest request = inv.getArgument(0);
            String query = request.getQuery() == null ? "" : request.getQuery();
            if (query.startsWith("SETI")) {
                // 原 query：命中 99（子路不会命中它）
                return List.of(Document.builder().id("99").text("原路径专属命中").score(0.8).build());
            }
            long id = query.contains("射电频段") ? 11L : 12L;
            return List.of(Document.builder().id(String.valueOf(id)).text("子路命中").score(0.8).build());
        });
        stubRows(100L, Map.of(11, "射电频段 1420 MHz", 12, "日地距离 1.5 亿公里", 99, "原路径专属内容"));

        RecallResult result = service.recall(KB_ID, TWO_HOP, null, null);

        assertThat(result.decomposed()).isTrue();
        assertThat(result.hits()).extracting(RecallResult.Hit::chunkId)
                .as("原路径席位必须保留").contains(99L);
        assertThat(result.hits().size()).isLessThanOrEqualTo(5);
    }

    @Test
    void subModeHybridOverridesSubRetrievalOnly() {
        props.getMultihop().setSubMode(RetrievalProperties.Multihop.SubMode.HYBRID);
        when(hybridRetrievalService.search(anyLong(), anyString(), anyInt(), anyDouble()))
                .thenAnswer(inv -> List.of(new HybridRetrievalService.HybridHit(
                        String.valueOf(inv.<String>getArgument(1)).contains("射电频段") ? 11L : 12L,
                        0.03, 0.9, 1.2, "hybrid")));
        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenReturn(
                List.of(Document.builder().id("99").text("原路径").score(0.8).build()));
        stubRows(100L, Map.of(11, "射电频段 1420 MHz", 12, "日地距离 1.5 亿公里", 99, "原路径内容"));

        RecallResult result = service.recall(KB_ID, TWO_HOP, null, null);

        assertThat(result.decomposed()).isTrue();
        assertThat(result.retrievalMode()).isEqualTo("HYBRID");
        assertThat(result.hits()).extracting(RecallResult.Hit::chunkId).contains(99L);
    }

    @Test
    void contextEnabledAttachesNeighbourTextAndSourceRef() {
        props.getContext().setEnabled(true);
        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenReturn(
                List.of(Document.builder().id("11").text("向量文本").score(0.8).build()));
        // 单请求命中 11（seq=2），邻居 seq1/seq3
        when(jdbc.queryForList(anyString(), any(Object[].class))).thenReturn(List.of(
                Map.of("id", 1L, "doc_id", 100L, "seq", 1, "content", "邻居上文", "source_ref", "第1页",
                        "filename", "doc.pdf"),
                Map.of("id", 11L, "doc_id", 100L, "seq", 2, "content", "中心段落", "source_ref", "第2页",
                        "filename", "doc.pdf"),
                Map.of("id", 3L, "doc_id", 100L, "seq", 3, "content", "邻居下文", "source_ref", "第3页",
                        "filename", "doc.pdf")));

        RecallResult result = service.recall(KB_ID, "珀金几岁进入皇家化学学院？", null, null);

        assertThat(result.decomposed()).isFalse();
        assertThat(result.hits()).hasSize(1);
        RecallResult.Hit hit = result.hits().get(0);
        assertThat(hit.contextText()).contains("邻居上文").contains("中心段落").contains("邻居下文");
        assertThat(hit.contextChars()).isEqualTo(hit.contextText().length());
        assertThat(hit.sourceRef()).isEqualTo("第2页");
        assertThat(hit.contextTruncated()).isFalse();
    }

    /**
     * 必修 2：{@code RecallService} 的 seat-strategy 解析（DIVERSE vs RANK）必须真正生效——
     * 把 {@code getSeatStrategy()==DIVERSE} 改成恒 false 必须让本用例红。
     */
    @Test
    void seatStrategyDiverseChangesFinalSeatsComparedToRank() {
        // 原 query 的三条：前两条同文档（100），第三条换文档（200）
        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenAnswer(inv -> {
            SearchRequest request = inv.getArgument(0);
            String query = request.getQuery() == null ? "" : request.getQuery();
            if (query.startsWith("SETI")) {
                return List.of(
                        Document.builder().id("701").text("原路径1").score(0.9).build(),
                        Document.builder().id("702").text("原路径2").score(0.85).build(),
                        Document.builder().id("703").text("原路径3").score(0.8).build());
            }
            long id = query.contains("射电频段") ? 11L : 12L;
            return List.of(Document.builder().id(String.valueOf(id)).text("子路").score(0.7).build());
        });
        stubRows(100L, Map.of(11, "射电频段 1420 MHz", 12, "日地距离 1.5 亿公里",
                701, "原路径1内容", 702, "原路径2内容", 703, "原路径3内容"));
        // 让 701/702 归同一文档、703 归另一文档
        when(jdbc.queryForList(anyString(), any(Object[].class))).thenReturn(List.of(
                Map.of("id", 11L, "doc_id", 300L, "seq", 1, "content", "射电频段 1420 MHz",
                        "source_ref", "第1页", "filename", "a.pdf"),
                Map.of("id", 12L, "doc_id", 301L, "seq", 1, "content", "日地距离 1.5 亿公里",
                        "source_ref", "第1页", "filename", "b.pdf"),
                Map.of("id", 701L, "doc_id", 100L, "seq", 1, "content", "原路径1内容",
                        "source_ref", "第1页", "filename", "c.pdf"),
                Map.of("id", 702L, "doc_id", 100L, "seq", 2, "content", "原路径2内容",
                        "source_ref", "第2页", "filename", "c.pdf"),
                Map.of("id", 703L, "doc_id", 200L, "seq", 3, "content", "原路径3内容",
                        "source_ref", "第3页", "filename", "d.pdf")));

        props.getMultihop().setSeatStrategy(RetrievalProperties.Multihop.SeatStrategy.RANK);
        RecallResult rank = service.recall(KB_ID, TWO_HOP, null, null);
        props.getMultihop().setSeatStrategy(RetrievalProperties.Multihop.SeatStrategy.DIVERSE);
        RecallResult diverse = service.recall(KB_ID, TWO_HOP, null, null);

        List<Long> rankOrig = rank.hits().stream()
                .filter(h -> h.chunkId() >= 700).map(RecallResult.Hit::chunkId).toList();
        List<Long> diverseOrig = diverse.hits().stream()
                .filter(h -> h.chunkId() >= 700).map(RecallResult.Hit::chunkId).toList();
        assertThat(rankOrig).as("RANK：原路径按名次取").containsExactly(701L, 702L, 703L);
        assertThat(diverseOrig).as("DIVERSE：先换文档再补名次").containsExactly(701L, 703L, 702L);
    }
}
