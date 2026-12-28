package com.example.ragagent.manage.admin.recall;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

import com.example.ragagent.manage.admin.common.BizException;
import com.example.ragagent.manage.admin.eval.QaTraceService;
import com.example.ragagent.manage.admin.knowledge.KnowledgeBaseMapper;
import com.example.ragagent.manage.admin.knowledge.QaConfigService;
import com.example.ragagent.manage.admin.knowledge.entity.KnowledgeBase;
import com.example.ragagent.manage.admin.recall.dto.RecallResult;
import com.example.ragagent.manage.admin.retrieval.HybridRetrievalService;
import com.example.ragagent.manage.admin.retrieval.QueryRewriteService;
import com.example.ragagent.manage.admin.retrieval.RerankService;
import com.example.ragagent.manage.admin.retrieval.RetrievalProperties;

/**
 * 召回排序 / 阈值边界单测（排期 M3 工程验收项：
 * "召回排序/阈值边界有单测"）。
 *
 * <p>纯 Mockito 单测，不起 Spring 上下文——检索/联查/权限均为外协，
 * 按契约打桩即可覆盖排名重排、阈值双防线与参数越界。</p>
 */
class RecallServiceTest {

    private static final Long KB_ID = 1L;

    private VectorStore vectorStore;
    private JdbcTemplate jdbc;
    private KnowledgeBaseMapper kbMapper;
    private QaConfigService qaConfigService;
    private HybridRetrievalService hybridRetrievalService;
    private RetrievalProperties retrievalProperties;
    private RerankService rerankService;
    private QueryRewriteService queryRewriteService;
    private com.example.ragagent.manage.admin.retrieval.RetrievalPolicyResolver policyResolver;
    private QaTraceService qaTraceService;
    private RecallService service;

    @BeforeEach
    void setUp() {
        vectorStore = mock(VectorStore.class);
        jdbc = mock(JdbcTemplate.class);
        kbMapper = mock(KnowledgeBaseMapper.class);
        qaConfigService = mock(QaConfigService.class);

        // 管理员上下文（requireVisible 短路路径）
        SecurityContextHolder.getContext().setAuthentication(new TestingAuthenticationToken(
                1L, null, List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));
        when(kbMapper.selectById(KB_ID)).thenReturn(new KnowledgeBase());
        // 库配置默认（参数缺省时的回落源）
        when(qaConfigService.effective(KB_ID)).thenReturn(new QaConfigService.Effective(5, 0.50));

        // G1 混合检索外协（默认 mode=vector 时不会被调用）
        HybridRetrievalService hybridRetrievalService = mock(HybridRetrievalService.class);
        RetrievalProperties retrievalProperties = new RetrievalProperties();
        // G2 rerank：旧用例（topK=topN 等）按 rerank 关闭基线跑；rerank 专项用例单独开启
        retrievalProperties.getRerank().setEnabled(false);
        RerankService rerankService = mock(RerankService.class);
        when(rerankService.isEnabled()).thenReturn(false);
        // 默认桩：原序降级（等价真实服务 disabled/降级路径）；rerank 专项用例覆盖返回值
        when(rerankService.rerank(anyString(), org.mockito.ArgumentMatchers.anyList(), org.mockito.ArgumentMatchers.any()))
                .thenAnswer(inv -> {
                    List<String> docs = inv.getArgument(1);
                    List<Integer> order = new java.util.ArrayList<>();
                    for (int i = 0; i < docs.size(); i++) {
                        order.add(i);
                    }
                    return new RerankService.RerankResult(order, null, false);
                });
        // G3 Query 改写：默认透传原 query（改写专项用例单独覆盖）
        QueryRewriteService queryRewriteService = mock(QueryRewriteService.class);
        when(queryRewriteService.rewrite(anyString(), org.mockito.ArgumentMatchers.anyBoolean()))
                .thenAnswer(inv -> inv.getArgument(0));
        qaTraceService = mock(QaTraceService.class);
        policyResolver = mock(com.example.ragagent.manage.admin.retrieval.RetrievalPolicyResolver.class);
        when(policyResolver.resolve(org.mockito.ArgumentMatchers.any())).thenAnswer(inv ->
                new com.example.ragagent.manage.admin.retrieval.RetrievalPolicyResolver.Policy(
                        retrievalProperties.getMode(), retrievalProperties.getRerank().isEnabled(),
                        retrievalProperties.getQueryRewrite().isEnabled()));
        com.example.ragagent.manage.admin.retrieval.MultiHopDecomposer decomposer =
                new com.example.ragagent.manage.admin.retrieval.MultiHopDecomposer(retrievalProperties);
        com.example.ragagent.manage.admin.recall.AdjacentContextAssembler assembler =
                new com.example.ragagent.manage.admin.recall.AdjacentContextAssembler(jdbc, retrievalProperties);
        service = new RecallService(vectorStore, jdbc, kbMapper, qaConfigService,
                hybridRetrievalService, retrievalProperties, rerankService, queryRewriteService,
                qaTraceService, policyResolver,
                new com.example.ragagent.manage.admin.retrieval.TableLookupRouter(retrievalProperties),
                decomposer, assembler);
        this.hybridRetrievalService = hybridRetrievalService;
        this.retrievalProperties = retrievalProperties;
        this.rerankService = rerankService;
        this.queryRewriteService = queryRewriteService;
        this.policyResolver = policyResolver;
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    // ===== 检索桩 =====

    private void stubSearch(List<Document> docs) {
        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenReturn(docs);
    }

    /** DB 联查桩：existsIds 中的分段返回权威行（filename/seq/content），其余查不到（已删）。 */
    private void stubDbRows(Long... existsIds) {
        List<Map<String, Object>> rows = new java.util.ArrayList<>();
        for (Long id : existsIds) {
            rows.add(Map.of(
                    "id", id,
                    "doc_id", 100L,
                    "seq", 3,
                    "content", "库内权威内容" + id,
                    "filename", "doc.pdf"));
        }
        when(jdbc.queryForList(anyString(), any(Object[].class))).thenReturn(rows);
    }

    private static Document hit(String id, double score) {
        return Document.builder().id(id).text("向量侧文本").score(score).build();
    }

    /** DB 联查桩（按分段给不同文本，id 从 11 递增；顺序即检索融合序）。 */
    private void stubDbRowsWithContents(String... contents) {
        List<Map<String, Object>> rows = new java.util.ArrayList<>();
        for (int i = 0; i < contents.length; i++) {
            rows.add(Map.of(
                    "id", 11L + i,
                    "doc_id", 100L,
                    "seq", i + 1,
                    "content", contents[i],
                    "filename", "doc.pdf"));
        }
        when(jdbc.queryForList(anyString(), any(Object[].class))).thenReturn(rows);
    }

    // ===== 排序与过滤 =====

    @Test
    void rankRenumberedContinuouslyAfterDroppingDeletedChunk() {
        // 3 条命中分数降序 0.9/0.8/0.7；中间一条分段已从库中删除（向量残留兜底场景）
        stubSearch(List.of(hit("11", 0.9), hit("22", 0.8), hit("33", 0.7)));
        stubDbRows(11L, 33L); // 22 查不到

        RecallResult result = service.recall(KB_ID, "问题", null, null);

        assertThat(result.hits()).hasSize(2);
        // 排名连续无空洞（1、2），分数保持降序
        assertThat(result.hits().get(0).rank()).isEqualTo(1);
        assertThat(result.hits().get(0).chunkId()).isEqualTo(11L);
        assertThat(result.hits().get(1).rank()).isEqualTo(2);
        assertThat(result.hits().get(1).chunkId()).isEqualTo(33L);
        // 展示内容取库内权威值（非向量侧文本）
        assertThat(result.hits().get(0).content()).isEqualTo("库内权威内容11");
        assertThat(result.hits().get(0).filename()).isEqualTo("doc.pdf");
    }

    @Test
    void thresholdFiltersHitsBelowValue() {
        // 阈值 0.5：0.9 保留、0.35 被滤（即便存储层未过滤，客户端双防线也拦）
        stubSearch(List.of(hit("11", 0.9), hit("22", 0.35)));
        stubDbRows(11L, 22L);

        RecallResult result = service.recall(KB_ID, "问题", null, 0.5);

        assertThat(result.hits()).hasSize(1);
        assertThat(result.hits().get(0).score()).isGreaterThanOrEqualTo(0.5);
        assertThat(result.threshold()).isEqualTo(0.5);
    }

    @Test
    void emptySearchYieldsEmptyHitsNotError() {
        stubSearch(List.of());

        RecallResult result = service.recall(KB_ID, "无关问题", null, null);

        assertThat(result.hits()).isEmpty();
        assertThat(result.topN()).isEqualTo(5); // 库配置回落
    }

    // ===== 临时参数 =====

    @Test
    void absentParamsFallBackToQaConfigAndArePassedToSearch() {
        stubSearch(List.of());
        when(qaConfigService.effective(KB_ID)).thenReturn(new QaConfigService.Effective(7, 0.60));

        service.recall(KB_ID, "问题", null, null);

        ArgumentCaptor<SearchRequest> captor = ArgumentCaptor.forClass(SearchRequest.class);
        verify(vectorStore).similaritySearch(captor.capture());
        assertThat(captor.getValue().getTopK()).isEqualTo(7);
        assertThat(captor.getValue().getSimilarityThreshold()).isEqualTo(0.60);
    }

    @Test
    void tempParamsOverrideConfigForThisCallOnly() {
        stubSearch(List.of());

        RecallResult result = service.recall(KB_ID, "问题", 3, 0.9);

        ArgumentCaptor<SearchRequest> captor = ArgumentCaptor.forClass(SearchRequest.class);
        verify(vectorStore).similaritySearch(captor.capture());
        assertThat(captor.getValue().getTopK()).isEqualTo(3);
        assertThat(captor.getValue().getSimilarityThreshold()).isEqualTo(0.9);
        assertThat(result.topN()).isEqualTo(3);
        // 配置服务仅被读取、绝不写入（仅当次生效语义）
        verify(qaConfigService).effective(KB_ID);
    }

    // ===== 越界与必填 =====

    @Test
    void invalidParamsRejectedWith400() {
        // TopN 越界
        assertThatThrownBy(() -> service.recall(KB_ID, "问题", 0, null))
                .isInstanceOf(BizException.class).hasMessageContaining("1~20");
        assertThatThrownBy(() -> service.recall(KB_ID, "问题", 21, null))
                .isInstanceOf(BizException.class).hasMessageContaining("1~20");
        // 阈值越界
        assertThatThrownBy(() -> service.recall(KB_ID, "问题", null, -0.1))
                .isInstanceOf(BizException.class).hasMessageContaining("0~1");
        assertThatThrownBy(() -> service.recall(KB_ID, "问题", null, 1.1))
                .isInstanceOf(BizException.class).hasMessageContaining("0~1");
        // 问题必填
        assertThatThrownBy(() -> service.recall(KB_ID, "  ", null, null))
                .isInstanceOf(BizException.class).hasMessageContaining("请输入问题");
        assertThatThrownBy(() -> service.recall(KB_ID, null, null, null))
                .isInstanceOf(BizException.class).hasMessageContaining("请输入问题");

        verifyNoInteractions(vectorStore);
    }

    // ===== G1 混合检索：mode 开关、降级与出参口径 =====

    @Test
    void vectorModeNeverTouchesHybrid() {
        // 默认 mode=vector：行为与现状一致，hybrid 外协完全不参与
        stubSearch(List.of(hit("11", 0.9)));
        stubDbRows(11L);

        RecallResult result = service.recall(KB_ID, "问题", null, null);

        assertThat(result.hits()).hasSize(1);
        assertThat(result.hits().get(0).source()).isEqualTo("vector");
        assertThat(result.hits().get(0).fusionScore()).isNull();
        assertThat(result.retrievalMode()).isEqualTo("VECTOR");
        assertThat(result.modeDegraded()).isFalse();
        org.mockito.Mockito.verifyNoInteractions(hybridRetrievalService);
    }

    @Test
    void hybridModeUsesFusedOrderAndEnrichesFromDb() {
        retrievalProperties.setMode(RetrievalProperties.Mode.HYBRID);
        // 融合序：1(两路) → 3(仅 bm25)；2 号分段已删 → 跳过后 rank 连续
        when(hybridRetrievalService.search(org.mockito.ArgumentMatchers.eq(KB_ID),
                anyString(), org.mockito.ArgumentMatchers.eq(5), org.mockito.ArgumentMatchers.eq(0.5)))
                .thenReturn(List.of(
                        new HybridRetrievalService.HybridHit(1L, 0.032, 0.9, "hybrid"),
                        new HybridRetrievalService.HybridHit(2L, 0.020, null, "bm25"),
                        new HybridRetrievalService.HybridHit(3L, 0.016, null, "bm25")));
        stubDbRows(1L, 3L); // 2 查不到（已删）

        RecallResult result = service.recall(KB_ID, "问题", null, null);

        assertThat(result.hits()).hasSize(2);
        assertThat(result.hits().get(0).chunkId()).isEqualTo(1L);
        assertThat(result.hits().get(0).source()).isEqualTo("hybrid");
        assertThat(result.hits().get(0).score()).isEqualTo(0.9); // dense 原始分展示
        assertThat(result.hits().get(0).fusionScore()).isEqualTo(0.032);
        assertThat(result.hits().get(1).rank()).isEqualTo(2);
        assertThat(result.hits().get(1).chunkId()).isEqualTo(3L);
        assertThat(result.hits().get(1).source()).isEqualTo("bm25");
        // vector 模式的向量检索完全未被调用
        org.mockito.Mockito.verifyNoInteractions(vectorStore);
    }

    @Test
    void hybridHitExposesRawBm25ScoreOnResult() {
        retrievalProperties.setMode(RetrievalProperties.Mode.HYBRID);
        when(hybridRetrievalService.search(org.mockito.ArgumentMatchers.eq(KB_ID),
                anyString(), org.mockito.ArgumentMatchers.anyInt(),
                org.mockito.ArgumentMatchers.anyDouble()))
                .thenReturn(List.of(
                        new HybridRetrievalService.HybridHit(1L, 0.032, 0.9, 22.5, "hybrid"),
                        new HybridRetrievalService.HybridHit(3L, 0.016, null, 12.25, "bm25")));
        stubDbRows(1L, 3L);

        RecallResult result = service.recall(KB_ID, "问题", null, null);

        assertThat(result.hits().get(0).bm25Score()).isEqualTo(22.5);
        assertThat(result.hits().get(1).bm25Score()).isEqualTo(12.25);
    }

    @Test
    void hybridFailureFallsBackToVectorPathWithoutError() {
        retrievalProperties.setMode(RetrievalProperties.Mode.HYBRID);
        when(hybridRetrievalService.search(org.mockito.ArgumentMatchers.eq(KB_ID),
                anyString(), org.mockito.ArgumentMatchers.anyInt(),
                org.mockito.ArgumentMatchers.anyDouble()))
                .thenThrow(new RuntimeException("v2 collection not loaded"));
        stubSearch(List.of(hit("11", 0.9)));
        stubDbRows(11L);

        RecallResult result = service.recall(KB_ID, "问题", null, null);

        // 降级纯向量：结果来自 v1，不允许 500
        assertThat(result.hits()).hasSize(1);
        assertThat(result.hits().get(0).chunkId()).isEqualTo(11L);
        assertThat(result.hits().get(0).source()).isEqualTo("vector");
        // 实际执行=vector，配置为 hybrid 但降级
        assertThat(result.retrievalMode()).isEqualTo("VECTOR");
        assertThat(result.modeDegraded()).isTrue();
        assertThat(capturedTrace().retrievalMode()).isEqualTo("VECTOR");
    }

    @Test
    void hybridEmptyResultReturnsEmptyHits() {
        retrievalProperties.setMode(RetrievalProperties.Mode.HYBRID);
        when(hybridRetrievalService.search(org.mockito.ArgumentMatchers.eq(KB_ID),
                anyString(), org.mockito.ArgumentMatchers.anyInt(),
                org.mockito.ArgumentMatchers.anyDouble()))
                .thenReturn(List.of());

        RecallResult result = service.recall(KB_ID, "问题", null, null);

        assertThat(result.hits()).isEmpty();
        org.mockito.Mockito.verifyNoInteractions(vectorStore);
    }

    // ===== G2 rerank 接线 =====

    @Test
    void rerankEnabledExpandsCandidatesAndReordersHits() {
        // 开启 rerank：候选放大 = min(32, topN*factor)；rerank 返回逆序 → 命中按新序、带 rerankScore
        retrievalProperties.getRerank().setEnabled(true);
        when(rerankService.isEnabled()).thenReturn(true);
        when(rerankService.rerank(anyString(), org.mockito.ArgumentMatchers.anyList(), org.mockito.ArgumentMatchers.any()))
                .thenReturn(new RerankService.RerankResult(List.of(1, 0), List.of(5.0, 1.0), true));

        stubSearch(List.of(hit("11", 0.9), hit("22", 0.8)));
        stubDbRows(11L, 22L);

        RecallResult result = service.recall(KB_ID, "问题", null, null);

        // 候选放大后的检索请求：topK = 20（5×4，<32）
        ArgumentCaptor<SearchRequest> captor = ArgumentCaptor.forClass(SearchRequest.class);
        verify(vectorStore).similaritySearch(captor.capture());
        assertThat(captor.getValue().getTopK()).isEqualTo(20);
        // rerank 逆序：22 排第一，11 第二；rerankScore 对齐
        assertThat(result.hits()).extracting(RecallResult.Hit::chunkId).containsExactly(22L, 11L);
        assertThat(result.hits().get(0).rerankScore()).isEqualTo(5.0);
        assertThat(result.hits().get(1).rerankScore()).isEqualTo(1.0);
        assertThat(result.hits().get(0).rank()).isEqualTo(1);
    }

    @Test
    void rerankFallbackKeepsOriginalOrderAndNullScores() {
        // rerank 降级（applied=false，order 原序）→ 命中保持检索原序、rerankScore=null
        retrievalProperties.getRerank().setEnabled(true);
        when(rerankService.isEnabled()).thenReturn(true);
        when(rerankService.rerank(anyString(), org.mockito.ArgumentMatchers.anyList(), org.mockito.ArgumentMatchers.any()))
                .thenReturn(new RerankService.RerankResult(List.of(0, 1), null, false));

        stubSearch(List.of(hit("11", 0.9), hit("22", 0.8)));
        stubDbRows(11L, 22L);

        RecallResult result = service.recall(KB_ID, "问题", null, null);

        assertThat(result.hits()).extracting(RecallResult.Hit::chunkId).containsExactly(11L, 22L);
        assertThat(result.hits()).allSatisfy(h -> assertThat(h.rerankScore()).isNull());
        assertThat(result.hits().get(0).rank()).isEqualTo(1);
    }

    @Test
    void rerankAppliesToHybridModeToo() {
        retrievalProperties.setMode(RetrievalProperties.Mode.HYBRID);
        retrievalProperties.getRerank().setEnabled(true);
        when(rerankService.isEnabled()).thenReturn(true);
        when(hybridRetrievalService.search(org.mockito.ArgumentMatchers.eq(KB_ID),
                anyString(), org.mockito.ArgumentMatchers.eq(20),
                org.mockito.ArgumentMatchers.anyDouble()))
                .thenReturn(List.of(
                        new HybridRetrievalService.HybridHit(1L, 0.03, 0.9, "hybrid"),
                        new HybridRetrievalService.HybridHit(3L, 0.02, null, "bm25")));
        when(rerankService.rerank(anyString(), org.mockito.ArgumentMatchers.anyList(), org.mockito.ArgumentMatchers.any()))
                .thenReturn(new RerankService.RerankResult(List.of(1, 0), List.of(4.0, 2.0), true));
        stubDbRows(1L, 3L);

        RecallResult result = service.recall(KB_ID, "问题", null, null);

        assertThat(result.hits()).extracting(RecallResult.Hit::chunkId).containsExactly(3L, 1L);
        assertThat(result.hits().get(0).source()).isEqualTo("bm25");
        assertThat(result.hits().get(1).source()).isEqualTo("hybrid");
        org.mockito.Mockito.verifyNoInteractions(vectorStore);
    }

    @Test
    void rewritesQueryBeforeRetrievalAndExposesEffectiveQuery() {
        // G3/B1：改写结果用于检索；effectiveQuery 记录实际查询，applied=true
        when(policyResolver.resolve(org.mockito.ArgumentMatchers.any())).thenReturn(
                new com.example.ragagent.manage.admin.retrieval.RetrievalPolicyResolver.Policy(
                        RetrievalProperties.Mode.VECTOR, false, true));
        when(queryRewriteService.rewrite(anyString(), org.mockito.ArgumentMatchers.anyBoolean()))
                .thenReturn("数据库 连接 配置 安装步骤");
        stubSearch(List.of(hit("11", 0.9)));
        stubDbRows(11L);

        RecallResult result = service.recall(KB_ID, "请问这个怎么弄？", null, null);

        ArgumentCaptor<SearchRequest> captor = ArgumentCaptor.forClass(SearchRequest.class);
        verify(vectorStore).similaritySearch(captor.capture());
        assertThat(captor.getValue().getQuery()).isEqualTo("数据库 连接 配置 安装步骤");
        assertThat(result.effectiveQuery()).isEqualTo("数据库 连接 配置 安装步骤");
        assertThat(result.effectiveQueryRewriteEnabled()).isTrue();
        assertThat(result.queryRewriteApplied()).isTrue();
    }

    @Test
    void rewriteFallbackKeepsOriginalQuery() {
        // B1：开关开但改写未发生（超时/短路/返回原句）→ effective=true 且 applied=false
        when(policyResolver.resolve(org.mockito.ArgumentMatchers.any())).thenReturn(
                new com.example.ragagent.manage.admin.retrieval.RetrievalPolicyResolver.Policy(
                        RetrievalProperties.Mode.VECTOR, false, true));
        when(queryRewriteService.rewrite(anyString(), org.mockito.ArgumentMatchers.anyBoolean()))
                .thenAnswer(inv -> inv.getArgument(0));
        stubSearch(List.of(hit("11", 0.9)));
        stubDbRows(11L);

        RecallResult result = service.recall(KB_ID, "原始问题内容", null, null);

        ArgumentCaptor<SearchRequest> captor = ArgumentCaptor.forClass(SearchRequest.class);
        verify(vectorStore).similaritySearch(captor.capture());
        assertThat(captor.getValue().getQuery()).isEqualTo("原始问题内容");
        assertThat(result.effectiveQuery()).isEqualTo("原始问题内容");
        assertThat(result.effectiveQueryRewriteEnabled()).isTrue();
        assertThat(result.queryRewriteApplied()).isFalse();
    }

    @Test
    void circuitOpenFallsBackToShallowPoolTopN() {
        // P1.1-S7 核心：rerank 熔断打开 → 候选深度回落 topN（不是深池），
        // 避免“无 rerank 的深池 RRF”导致 Recall 0.72→0.52 + P95 690ms。
        retrievalProperties.getRerank().setEnabled(true);
        when(rerankService.isEnabled()).thenReturn(true);
        when(rerankService.isCircuitOpen()).thenReturn(true);
        stubSearch(List.of(hit("11", 0.9), hit("22", 0.8)));
        stubDbRows(11L, 22L);

        RecallResult result = service.recall(KB_ID, "问题", null, null);

        ArgumentCaptor<SearchRequest> captor = ArgumentCaptor.forClass(SearchRequest.class);
        verify(vectorStore).similaritySearch(captor.capture());
        assertThat(captor.getValue().getTopK())
                .as("熔断打开时检索深度必须回落 topN(=5)，而不是 topN×factor=20")
                .isEqualTo(5);
        // 熔断时不再发起 rerank 调用（rerankActive=false 分支）
        org.mockito.Mockito.verify(rerankService, org.mockito.Mockito.never())
                .rerank(anyString(), org.mockito.ArgumentMatchers.anyList(), org.mockito.ArgumentMatchers.any());
        assertThat(result.hits()).extracting(RecallResult.Hit::rerankScore).containsOnlyNulls();
    }

    @Test
    void circuitOpenHybridAlsoUsesShallowPool() {
        retrievalProperties.setMode(RetrievalProperties.Mode.HYBRID);
        retrievalProperties.getRerank().setEnabled(true);
        when(rerankService.isEnabled()).thenReturn(true);
        when(rerankService.isCircuitOpen()).thenReturn(true);
        when(hybridRetrievalService.search(org.mockito.ArgumentMatchers.eq(KB_ID),
                anyString(), org.mockito.ArgumentMatchers.eq(5),
                org.mockito.ArgumentMatchers.anyDouble()))
                .thenReturn(List.of(new HybridRetrievalService.HybridHit(1L, 0.03, 0.9, "hybrid")));
        stubDbRows(1L);

        RecallResult result = service.recall(KB_ID, "问题", null, null);

        assertThat(result.hits()).hasSize(1);
        assertThat(result.hits().get(0).rerankScore()).isNull();
    }

    @Test
    void rerankTruncatesToTopN() {
        retrievalProperties.getRerank().setEnabled(true);
        when(rerankService.isEnabled()).thenReturn(true);
        when(rerankService.rerank(anyString(), org.mockito.ArgumentMatchers.anyList(), org.mockito.ArgumentMatchers.any()))
                .thenReturn(new RerankService.RerankResult(List.of(2, 1, 0), List.of(3.0, 2.0, 1.0), true));
        stubSearch(List.of(hit("11", 0.9), hit("22", 0.8), hit("33", 0.7)));
        stubDbRows(11L, 22L, 33L);

        RecallResult result = service.recall(KB_ID, "问题", 2, null);

        assertThat(result.hits()).extracting(RecallResult.Hit::chunkId).containsExactly(33L, 22L);
        assertThat(result.hits()).hasSize(2);
    }

    // ===== G2 rerank 池深/硬上限（P1.2-S37：取消 char-budget 截断） =====

    @Test
    @SuppressWarnings("unchecked")
    void allPoolCandidatesAreRerankedRegardlessOfCharBudget() {
        // S37：char-budget 不再截断候选；5 段（即使预算极小）全部送 rerank，tailTruncated=0。
        retrievalProperties.getRerank().setEnabled(true);
        retrievalProperties.getRerank().setCharBudget(1);
        when(rerankService.isEnabled()).thenReturn(true);
        when(rerankService.rerank(anyString(), org.mockito.ArgumentMatchers.anyList(), org.mockito.ArgumentMatchers.any()))
                .thenReturn(new RerankService.RerankResult(List.of(1, 0, 2, 3, 4),
                        List.of(3.0, 1.0, 0.9, 0.8, 0.7), true));

        stubSearch(List.of(hit("11", 0.9), hit("12", 0.8), hit("13", 0.7),
                hit("14", 0.6), hit("15", 0.5)));
        stubDbRowsWithContents("甲甲甲甲甲甲甲甲", "乙乙乙乙乙乙乙乙", "丙丙丙丙丙丙丙丙",
                "丁丁丁丁丁丁丁丁", "戊戊戊戊戊戊戊戊");

        RecallResult result = service.recall(KB_ID, "问题", null, null);

        ArgumentCaptor<List<String>> docsCaptor = ArgumentCaptor.forClass(List.class);
        verify(rerankService).rerank(anyString(), docsCaptor.capture(), org.mockito.ArgumentMatchers.any());
        assertThat(docsCaptor.getValue())
                .as("池内全部候选都参与打分（不再按 char-budget 冻结尾部）")
                .hasSize(5);
        assertThat(result.tailTruncated()).isZero();
        assertThat(result.hits()).extracting(RecallResult.Hit::chunkId)
                .containsExactly(12L, 11L, 13L, 14L, 15L);
        assertThat(result.hits()).extracting(RecallResult.Hit::rerankScore)
                .doesNotContainNull();
    }

    @Test
    @SuppressWarnings("unchecked")
    void hardCapTruncatesTailAndKeepsDenseOrder() {
        // 硬上限保护：maxRerankCandidates=2 → 只重排前 2 条，尾部 3 条按原序追加，tailTruncated=3。
        // 默认 tail-strategy=append 的守门用例（= 主干老行为，不许改语义）。
        retrievalProperties.getRerank().setEnabled(true);
        retrievalProperties.getRerank().setMaxRerankCandidates(2);
        when(rerankService.isEnabled()).thenReturn(true);
        when(rerankService.rerank(anyString(), org.mockito.ArgumentMatchers.anyList(), org.mockito.ArgumentMatchers.any()))
                .thenReturn(new RerankService.RerankResult(List.of(1, 0), List.of(3.0, 1.0), true));

        stubSearch(List.of(hit("11", 0.9), hit("12", 0.8), hit("13", 0.7),
                hit("14", 0.6), hit("15", 0.5)));
        stubDbRowsWithContents("甲", "乙", "丙", "丁", "戊");

        RecallResult result = service.recall(KB_ID, "问题", null, null);

        ArgumentCaptor<List<String>> docsCaptor = ArgumentCaptor.forClass(List.class);
        verify(rerankService).rerank(anyString(), docsCaptor.capture(), org.mockito.ArgumentMatchers.any());
        assertThat(docsCaptor.getValue()).hasSize(2);
        assertThat(result.tailTruncated()).isEqualTo(3);
        assertThat(result.hits()).extracting(RecallResult.Hit::chunkId)
                .containsExactly(12L, 11L, 13L, 14L, 15L);
        assertThat(result.hits()).extracting(RecallResult.Hit::rerankScore)
                .containsExactly(3.0, 1.0, null, null, null);
    }

    /**
     * 与上一条<b>同一输入</b>，只切换 tail-strategy=normalized：尾部不再原序追尾——
     * 检索分 0.7/0.6/0.5 与归一 rerank 分同尺度后，把归一为 0.0 的 11 压到队尾。
     * 两条并列展示就是"开关前后"的差异证据（默认仍是上一条的 append）。
     */
    @Test
    @SuppressWarnings("unchecked")
    void normalizedTailStrategyMergesByComparableScoreOnSameInput() {
        retrievalProperties.getRerank().setEnabled(true);
        retrievalProperties.getRerank().setMaxRerankCandidates(2);
        retrievalProperties.getRerank().setTailStrategy(
                RetrievalProperties.Rerank.TailStrategy.NORMALIZED);
        when(rerankService.isEnabled()).thenReturn(true);
        when(rerankService.rerank(anyString(), org.mockito.ArgumentMatchers.anyList(), org.mockito.ArgumentMatchers.any()))
                .thenReturn(new RerankService.RerankResult(List.of(1, 0), List.of(3.0, 1.0), true));

        stubSearch(List.of(hit("11", 0.9), hit("12", 0.8), hit("13", 0.7),
                hit("14", 0.6), hit("15", 0.5)));
        stubDbRowsWithContents("甲", "乙", "丙", "丁", "戊");

        RecallResult result = service.recall(KB_ID, "问题", null, null);

        ArgumentCaptor<List<String>> docsCaptor = ArgumentCaptor.forClass(List.class);
        verify(rerankService).rerank(anyString(), docsCaptor.capture(), org.mockito.ArgumentMatchers.any());
        assertThat(docsCaptor.getValue()).hasSize(2);
        assertThat(result.tailTruncated()).isEqualTo(3);
        assertThat(result.hits()).extracting(RecallResult.Hit::chunkId)
                .containsExactly(12L, 13L, 14L, 15L, 11L);
        assertThat(result.hits()).extracting(RecallResult.Hit::rerankScore)
                .containsExactly(3.0, null, null, null, 1.0);
    }

    @Test
    void rerankDisabledIgnoresHardCapAndKeepsOriginalOrder() {
        // rerank.enabled=false 分支必须与改动前一致：硬上限/池深都不生效，全量命中按原序。
        retrievalProperties.getRerank().setEnabled(false);
        retrievalProperties.getRerank().setMaxRerankCandidates(1);
        when(rerankService.isEnabled()).thenReturn(false);

        stubSearch(List.of(hit("11", 0.9), hit("22", 0.8), hit("33", 0.7)));
        stubDbRows(11L, 22L, 33L);

        RecallResult result = service.recall(KB_ID, "问题", null, null);

        assertThat(result.tailTruncated()).isZero();
        assertThat(result.hits()).extracting(RecallResult.Hit::chunkId)
                .containsExactly(11L, 22L, 33L);
        assertThat(result.hits()).extracting(RecallResult.Hit::rerankScore).containsOnlyNulls();
    }

    // ===== 批 2：截断尾部不沉底 / 显式重排上限 / 池深解耦 =====

    /**
     * 12 条候选、只重排前 8 条（max-rerank-candidates=8），第 10 条（id=20）是正确答案。
     * 修复前：尾部按原序追加 → top5 恒为 11..15，id=20 永远进不了 topN。
     * 修复后：尾部检索分与归一 rerank 分同尺度排序 → id=20 进 topN，且 rerankScore=null。
     */
    @Test
    @SuppressWarnings("unchecked")
    void truncatedTailCanRiseIntoTopNByComparableScore() {
        retrievalProperties.getRerank().setEnabled(true);
        retrievalProperties.getRerank().setMaxRerankCandidates(8);
        retrievalProperties.getRerank().setTailStrategy(
                RetrievalProperties.Rerank.TailStrategy.NORMALIZED);
        when(rerankService.isEnabled()).thenReturn(true);
        when(rerankService.rerank(anyString(), org.mockito.ArgumentMatchers.anyList(), org.mockito.ArgumentMatchers.any()))
                .thenReturn(new RerankService.RerankResult(List.of(0, 1, 2, 3, 4, 5, 6, 7),
                        List.of(10.0, 9.0, 8.0, 7.0, 6.0, 5.0, 4.0, 3.0), true));

        stubSearch(List.of(hit("11", 0.90), hit("12", 0.89), hit("13", 0.88), hit("14", 0.87),
                hit("15", 0.86), hit("16", 0.85), hit("17", 0.84), hit("18", 0.83),
                hit("19", 0.82), hit("20", 0.81), hit("21", 0.80), hit("22", 0.79)));
        stubDbRowsWithContents("甲", "乙", "丙", "丁", "戊", "己", "庚", "辛", "壬", "癸", "子", "丑");

        RecallResult result = service.recall(KB_ID, "问题", null, null); // topN=5

        ArgumentCaptor<List<String>> docsCaptor = ArgumentCaptor.forClass(List.class);
        verify(rerankService).rerank(anyString(), docsCaptor.capture(), org.mockito.ArgumentMatchers.any());
        assertThat(docsCaptor.getValue()).as("显式上限只重排 8 条").hasSize(8);
        assertThat(result.tailTruncated()).isEqualTo(4);
        assertThat(result.rerankedCount()).isEqualTo(8);
        // 修复前 top5 = 11..15（id=20 必红）；修复后 id=20 必须出现在 topN 内
        assertThat(result.hits()).extracting(RecallResult.Hit::chunkId).contains(20L);
        assertThat(result.hits()).filteredOn(h -> h.chunkId() == 20L).singleElement()
                .satisfies(h -> {
                    assertThat(h.rank()).isLessThanOrEqualTo(result.topN());
                    assertThat(h.rerankScore()).as("未重排不虚报 rerankScore").isNull();
                });
    }

    /** 同一场景把 topN 放宽到 12：12 条候选一条都不丢，且按"归一 rerank 分 vs 检索分"交错排序。 */
    @Test
    @SuppressWarnings("unchecked")
    void hardCapKeepsAllCandidatesInFinalRankingByMappedScore() {
        retrievalProperties.getRerank().setEnabled(true);
        retrievalProperties.getRerank().setMaxRerankCandidates(8);
        retrievalProperties.getRerank().setTailStrategy(
                RetrievalProperties.Rerank.TailStrategy.NORMALIZED);
        when(rerankService.isEnabled()).thenReturn(true);
        when(rerankService.rerank(anyString(), org.mockito.ArgumentMatchers.anyList(), org.mockito.ArgumentMatchers.any()))
                .thenReturn(new RerankService.RerankResult(List.of(0, 1, 2, 3, 4, 5, 6, 7),
                        List.of(10.0, 9.0, 8.0, 7.0, 6.0, 5.0, 4.0, 3.0), true));

        stubSearch(List.of(hit("11", 0.90), hit("12", 0.89), hit("13", 0.88), hit("14", 0.87),
                hit("15", 0.86), hit("16", 0.85), hit("17", 0.84), hit("18", 0.83),
                hit("19", 0.82), hit("20", 0.81), hit("21", 0.80), hit("22", 0.79)));
        stubDbRowsWithContents("甲", "乙", "丙", "丁", "戊", "己", "庚", "辛", "壬", "癸", "子", "丑");

        RecallResult result = service.recall(KB_ID, "问题", 12, null);

        assertThat(result.tailTruncated()).isEqualTo(4);
        // 1.0/0.857/0.714/... vs 尾部 0.82/0.81/0.80/0.79：尾部插到 12、13 之间，
        // 证明"其余候选仍参与最终排序"，不是被丢弃或整段追加在队尾。
        assertThat(result.hits()).extracting(RecallResult.Hit::chunkId).containsExactly(
                11L, 12L, 19L, 20L, 21L, 22L, 13L, 14L, 15L, 16L, 17L, 18L);
        assertThat(result.hits()).filteredOn(h -> h.chunkId() == 19L).singleElement()
                .satisfies(h -> assertThat(h.rerankScore()).isNull());
        assertThat(result.hits()).filteredOn(h -> h.chunkId() == 11L).singleElement()
                .satisfies(h -> assertThat(h.rerankScore()).isEqualTo(10.0));
    }

    /** 池深与 rerank 解耦：candidate-depth=12 + rerank 关闭 → 检索深度真是 12（旧代码只会取 topN=5）。 */
    @Test
    void candidateDepthDeepensPoolEvenWhenRerankDisabled() {
        retrievalProperties.getRerank().setEnabled(false);
        when(rerankService.isEnabled()).thenReturn(false);
        retrievalProperties.setCandidateDepth(12);
        stubSearch(List.of());

        service.recall(KB_ID, "问题", null, null);

        ArgumentCaptor<SearchRequest> captor = ArgumentCaptor.forClass(SearchRequest.class);
        verify(vectorStore).similaritySearch(captor.capture());
        assertThat(captor.getValue().getTopK())
                .as("深池 + 不重排由 candidate-depth 直接表达，不再回落 topN")
                .isEqualTo(12);
    }

    /**
     * 反例保护：rerank 本身判错（把错误段排第一、正确段压到第二）时，同尺度归一
     * 只处理"被截断沉底"，不翻转前缀内部已完成的 rerank 相对序——正确段仍排在错误段之后。
     */
    @Test
    void fusionDoesNotRescueRerankMisjudgmentWithinScoredPrefix() {
        retrievalProperties.getRerank().setEnabled(true);
        retrievalProperties.getRerank().setMaxRerankCandidates(4);
        retrievalProperties.getRerank().setTailStrategy(
                RetrievalProperties.Rerank.TailStrategy.NORMALIZED);
        when(rerankService.isEnabled()).thenReturn(true);
        when(rerankService.rerank(anyString(), org.mockito.ArgumentMatchers.anyList(), org.mockito.ArgumentMatchers.any()))
                .thenReturn(new RerankService.RerankResult(List.of(0, 1, 2, 3),
                        List.of(9.0, 1.0, 0.5, 0.4), true));

        // id=11 是错误段（rerank 第 1），id=12 是正确段（rerank 第 2）；尾部 15/16 有高分检索分
        stubSearch(List.of(hit("11", 0.90), hit("12", 0.89), hit("13", 0.88), hit("14", 0.87),
                hit("15", 0.86), hit("16", 0.85)));
        stubDbRowsWithContents("甲", "乙", "丙", "丁", "戊", "己");

        RecallResult result = service.recall(KB_ID, "问题", null, null);

        List<RecallResult.Hit> hits = result.hits();
        int wrongRank = hits.stream().filter(h -> h.chunkId() == 11L).findFirst().orElseThrow().rank();
        int correctRank = hits.stream().filter(h -> h.chunkId() == 12L).findFirst().orElseThrow().rank();
        assertThat(wrongRank).isLessThan(correctRank);
        assertThat(hits.get(0).chunkId()).as("rerank 第 1 名的判断不被尾部越级推翻").isEqualTo(11L);
    }

    // ===== G11a trace 口径（P1.1-S15 F3/F4/F6） =====

    private QaTraceService.TraceEntry capturedTrace() {
        ArgumentCaptor<QaTraceService.TraceEntry> captor =
                ArgumentCaptor.forClass(QaTraceService.TraceEntry.class);
        verify(qaTraceService).record(captor.capture());
        return captor.getValue();
    }

    @Test
    void hybridEmptyResultTraceRecordsHybridMode() {
        // F3：hybrid 成功但两路皆空 → trace 必须记 HYBRID（否则 mode 过滤漏样本）
        retrievalProperties.setMode(RetrievalProperties.Mode.HYBRID);
        when(hybridRetrievalService.search(org.mockito.ArgumentMatchers.eq(KB_ID),
                anyString(), org.mockito.ArgumentMatchers.anyInt(),
                org.mockito.ArgumentMatchers.anyDouble()))
                .thenReturn(List.of());

        RecallResult result = service.recall(KB_ID, "无命中问题", null, null);

        assertThat(result.hits()).isEmpty();
        assertThat(result.retrievalMode()).isEqualTo("HYBRID");
        assertThat(result.modeDegraded()).isFalse();
        assertThat(capturedTrace().retrievalMode()).isEqualTo(result.retrievalMode());
    }

    @Test
    void sessionIdFlowsIntoTraceWhenProvided() {
        // F4：问答路径把真实 sessionId 传进来 → trace.sessionId 一致
        stubSearch(List.of(hit("11", 0.9)));
        stubDbRows(11L);

        service.recall(KB_ID, "问题", null, null, "chat-1-2");

        assertThat(capturedTrace().sessionId()).isEqualTo("chat-1-2");
    }

    @Test
    void legacyRecallWithoutSessionIdWritesNullSession() {
        // F4：recall-test / 评测沿用旧 4 参重载 → sessionId 为 NULL（V8 注释口径）
        stubSearch(List.of(hit("11", 0.9)));
        stubDbRows(11L);

        service.recall(KB_ID, "问题", null, null);

        assertThat(capturedTrace().sessionId()).isNull();
    }

    @Test
    void traceHitsContentTruncatedTo500CharsButResponseHitsUntouched() {
        // F6：只截 trace 落库快照（防 hits_json 溢出），接口返回给前端的内容保持全文
        String longContent = "长".repeat(800);
        stubSearch(List.of(hit("11", 0.9)));
        stubDbRowsWithContents(longContent);

        RecallResult result = service.recall(KB_ID, "问题", null, null);

        Object traceContent = capturedTrace().hits().get(0).get("content");
        assertThat((String) traceContent).hasSize(500);
        assertThat(result.hits().get(0).content())
                .as("接口返回的 hits 不得被截断")
                .isEqualTo(longContent);
    }

    @Test
    void recallForToolDoesNotWriteTrace() {
        stubSearch(List.of(hit("11", 0.9)));
        stubDbRows(11L);

        RecallResult result = service.recallForTool(KB_ID, "问题", 5, 0.5);

        assertThat(result.hits()).hasSize(1);
        verifyNoInteractions(qaTraceService);
    }

    @Test
    void recallForToolEnforcesVisibilityByRealRequireVisible() {
        stubSearch(List.of(hit("11", 0.9)));
        stubDbRows(11L);

        SecurityContextHolder.getContext().setAuthentication(new TestingAuthenticationToken(
                1L, "n/a", List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));
        assertThat(service.recallForTool(KB_ID, "问题", 5, 0.5).hits()).hasSize(1);

        SecurityContextHolder.getContext().setAuthentication(new TestingAuthenticationToken(
                7L, "n/a", List.of(new SimpleGrantedAuthority("ROLE_USER"))));
        when(jdbc.queryForObject(org.mockito.ArgumentMatchers.contains("kb_authorization"),
                org.mockito.ArgumentMatchers.eq(Integer.class), any(), any())).thenReturn(1);
        assertThat(service.recallForTool(KB_ID, "问题", 5, 0.5).hits()).hasSize(1);

        SecurityContextHolder.clearContext();
        when(jdbc.queryForObject(org.mockito.ArgumentMatchers.contains("kb_authorization"),
                org.mockito.ArgumentMatchers.eq(Integer.class), any(), any())).thenReturn(0);
        assertThatThrownBy(() -> service.recallForTool(KB_ID, "问题", 5, 0.5))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getStatus())
                .isEqualTo(403);
        verifyNoInteractions(qaTraceService);
    }
}
