package com.example.ragagent.manage.admin.recall;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;

import com.example.ragagent.manage.admin.chunk.VectorSyncService;
import com.example.ragagent.manage.admin.common.BizException;
import com.example.ragagent.manage.admin.knowledge.KnowledgeBaseMapper;
import com.example.ragagent.manage.admin.knowledge.QaConfigService;
import com.example.ragagent.manage.admin.recall.dto.RecallResult;
import com.example.ragagent.manage.admin.eval.QaTraceService;
import com.example.ragagent.manage.admin.eval.TraceHits;
import com.example.ragagent.manage.admin.retrieval.HybridRetrievalService;
import com.example.ragagent.manage.admin.retrieval.QueryRewriteService;
import com.example.ragagent.manage.admin.retrieval.RetrievalPolicyResolver;
import com.example.ragagent.manage.admin.retrieval.RerankService;
import com.example.ragagent.manage.admin.retrieval.RetrievalProperties;

/**
 * 召回测试（排期 M3 #2 核心；功能设计 4.4）。
 *
 * <p>链路：权限校验 → 按库过滤（kb_id 元数据）+ 临时 TopN/阈值检索 Milvus
 * → DB 联查兜底 → 排名/分数/来源/内容出参。</p>
 *
 * <p><b>DB 联查的三重作用</b>：
 * ① 展示以库内为权威——即使向量删除失败残留旧文，展示也不会错位；
 * ② 过滤已删分段/文档（向量删除失败的兜底防线，验收"删除后立即召回不到"的最终保证）；
 * ③ 取 filename/seq 等展示字段（向量元数据只存 id 类信息）。</p>
 *
 * <p>临时参数（topN/threshold）仅当次生效、不写库；缺省回落库问答配置
 * （阶段 4 接入前用内置默认 5 / 0.50）。权限与文档列表同语义：
 * 管理员短路，普通用户必须有该库授权（否则 403 不泄露库信息）。</p>
 */
@Service
public class RecallService {

    private static final Logger log = LoggerFactory.getLogger(RecallService.class);

    private static final int MAX_TOP_N = 20;

    /** 深池候选的最大深度（topN×factor 的上限，防止 topN=20 时池过深）。 */
    private static final int MAX_CANDIDATE_DEPTH = 32;

    private final VectorStore vectorStore;
    private final JdbcTemplate jdbc;
    private final KnowledgeBaseMapper kbMapper;
    private final QaConfigService qaConfigService;
    private final HybridRetrievalService hybridRetrievalService;
    private final RetrievalProperties retrievalProperties;
    private final RerankService rerankService;
    private final QueryRewriteService queryRewriteService;
    private final QaTraceService qaTraceService;
    private final RetrievalPolicyResolver retrievalPolicyResolver;
    
    public RecallService(VectorStore vectorStore, JdbcTemplate jdbc, KnowledgeBaseMapper kbMapper,
                         QaConfigService qaConfigService, HybridRetrievalService hybridRetrievalService,
                         RetrievalProperties retrievalProperties, RerankService rerankService,
                         QueryRewriteService queryRewriteService, QaTraceService qaTraceService,
                         RetrievalPolicyResolver retrievalPolicyResolver) {
        this.vectorStore = vectorStore;
        this.jdbc = jdbc;
        this.kbMapper = kbMapper;
        this.qaConfigService = qaConfigService;
        this.hybridRetrievalService = hybridRetrievalService;
        this.retrievalProperties = retrievalProperties;
        this.rerankService = rerankService;
        this.queryRewriteService = queryRewriteService;
        this.qaTraceService = qaTraceService;
        this.retrievalPolicyResolver = retrievalPolicyResolver;
    }

    /**
     * 执行一次召回测试。
     *
     * @param topN      null → 回落该库问答配置的 TopN（功能设计 4.4："默认读取该库问答配置"）
     * @param threshold null → 回落该库问答配置的阈值
     */
    public RecallResult recall(Long kbId, String question, Integer topN, Double threshold) {
        // recall-test / 评测路径没有会话：sessionId 记 NULL（V8 注释：问答路径才有值）
        return recall(kbId, question, topN, threshold, null);
    }

    /**
     * 执行一次召回测试（带会话归因，P1.1-S15 F4）。
     *
     * @param sessionId 问答路径的真实 sessionId（写入 trace）；recall-test / 评测传 null。
     *                  旧 4 参重载保留，对外契约不变。
     */
    public RecallResult recall(Long kbId, String question, Integer topN, Double threshold,
                               String sessionId) {
        requireVisible(kbId);
        if (question == null || question.isBlank()) {
            throw new BizException(400, "请输入问题");
        }
        // S44：effective(kbId) 一次查询同时带回 row，策略从 row 解析——不再两次 select
        QaConfigService.Effective cfg = qaConfigService.effective(kbId);
        RetrievalPolicyResolver.Policy policy = retrievalPolicyResolver.resolve(cfg.row());
        int effectiveTopN = topN != null ? topN : cfg.topN();
        double effectiveThreshold = threshold != null ? threshold : cfg.threshold();
        // 临时参数越界拒绝（与问答配置同源口径，curl 直调同样被拒）
        if (effectiveTopN < 1 || effectiveTopN > MAX_TOP_N) {
            throw new BizException(400, "TopN 需在 1~" + MAX_TOP_N + " 之间");
        }
        if (effectiveThreshold < 0 || effectiveThreshold > 1) {
            throw new BizException(400, "相似度阈值需在 0~1 之间");
        }

        // G3：检索前置 Query 改写（失败/超时/空返回自动回退原 query，绝不 500）；
        // 改写结果仅用于检索，rerank 仍按用户原问题判断相关性（更贴近真实意图）。
        boolean effectiveQueryRewriteEnabled = policy.queryRewriteEnabled();
        String effectiveQuery = queryRewriteService.rewrite(question.strip(), effectiveQueryRewriteEnabled);
        boolean queryRewriteApplied = !effectiveQuery.equals(question.strip());

        long traceStart = System.currentTimeMillis();
        int rerankMs = 0;

        // 候选深度与 rerank 解耦（P1.1-S7）：只有 rerank「真正可用」才放大深池；
        // 关闭或熔断打开时回落浅池 topN——否则 rerank 不可用会退化成“无 rerank 的深池 RRF”，
        // 实测 Recall@5 从 0.72 掉到 0.52（dense 强命中被 BM25 尾部共现压过）。
        boolean rerankActive = policy.rerankEnabled() && !rerankService.isCircuitOpen();
        int candidateLimit = rerankActive
                ? Math.max(effectiveTopN, Math.min(
                        Math.min(retrievalProperties.getRerank().getMaxCandidates(), MAX_CANDIDATE_DEPTH),
                        effectiveTopN * retrievalProperties.getCandidateFactor()))
                : effectiveTopN;

        // ① 检索：hybrid 模式优先走 v2（dense+BM25+RRF）；失败自动降级纯向量（不许 500）
        List<Candidate> candidates = null;
        boolean usedHybrid = false;
        if (policy.mode() == RetrievalProperties.Mode.HYBRID) {
            try {
                List<HybridRetrievalService.HybridHit> hybridHits =
                        hybridRetrievalService.search(kbId, effectiveQuery, candidateLimit, effectiveThreshold);
                usedHybrid = true;
                candidates = new ArrayList<>(hybridHits.size());
                for (HybridRetrievalService.HybridHit h : hybridHits) {
                    // 展示口径：命中在 dense 路时展示其 COSINE 相似度（与 vector 模式同量纲）；
                    // 纯 BM25 命中无向量分，展示 RRF 融合分（小数值）——source 字段区分来源
                    double display = h.denseScore() != null ? h.denseScore() : h.fusedScore();
                    candidates.add(new Candidate(h.chunkId(), display,
                            h.source(), h.fusedScore(), h.bm25Score()));
                }
            } catch (Exception e) {
                log.warn("hybrid 检索失败，降级纯向量 kbId={} reason={}", kbId, e.getMessage());
            }
        }

        if (candidates == null) {
            // ①' 纯向量路径（vector 模式或 hybrid 降级；与既有行为完全一致）
            List<Document> raw;
            try {
                raw = vectorStore.similaritySearch(
                        VectorSyncService.searchRequest(effectiveQuery, candidateLimit, effectiveThreshold, kbId));
            } catch (Exception e) {
                log.error("召回检索失败 kbId={} reason={}", kbId, e.getMessage());
                throw new BizException(503, "召回服务不可用（向量模型未就绪），请稍后重试");
            }
            if (raw == null || raw.isEmpty()) {
                return new RecallResult(effectiveTopN, effectiveThreshold, List.of(), effectiveQuery,
                        recordTrace(kbId, question, effectiveQuery, List.of(), traceStart, 0, false, false,
                                sessionId), 0, 0, false,
                        actualMode(false), policy.mode() == RetrievalProperties.Mode.HYBRID,
                        effectiveQueryRewriteEnabled, queryRewriteApplied);
            }
            candidates = new ArrayList<>(raw.size());
            for (Document d : raw) {
                double score = d.getScore() == null ? 0.0 : d.getScore();
                if (score < effectiveThreshold) {
                    continue; // 兜底：即便存储层未应用阈值，此处也按阈值过滤
                }
                try {
                    candidates.add(new Candidate(Long.valueOf(d.getId()), score, "vector", null, null));
                } catch (NumberFormatException ignored) {
                    // 非本系统写入的向量 id（如历史实验集合混入）直接跳过
                }
            }
        }
        if (candidates.isEmpty()) {
            // F3：hybrid 成功但两路皆空时也要记真实模式（usedHybrid），
            // 否则按 mode=hybrid 过滤会漏掉「hybrid 真跑了但没命中」的样本。
            return new RecallResult(effectiveTopN, effectiveThreshold, List.of(), effectiveQuery,
                        recordTrace(kbId, question, effectiveQuery, List.of(), traceStart, 0, false, usedHybrid,
                                sessionId), 0, 0, false,
                        actualMode(usedHybrid),
                        policy.mode() == RetrievalProperties.Mode.HYBRID && !usedHybrid,
                        effectiveQueryRewriteEnabled, queryRewriteApplied);
        }

        // ② DB 联查：权威展示数据 + 过滤已删分段残留（向量删除失败的兜底防线）
        List<Long> hitIds = new ArrayList<>();
        for (Candidate c : candidates) {
            hitIds.add(c.chunkId());
        }
        Map<Long, Map<String, Object>> rowsById = loadChunkRows(kbId, hitIds);

        // ③ 过滤已删分段（向量残留）后进入 rerank
        List<Candidate> surviving = new ArrayList<>(candidates.size());
        List<String> texts = new ArrayList<>(candidates.size());
        for (Candidate c : candidates) {
            Map<String, Object> row = rowsById.get(c.chunkId());
            if (row == null) {
                continue; // 分段已删（向量残留）→ 不展示
            }
            surviving.add(c);
            texts.add((String) row.get("content"));
        }

        // ④ rerank 重排（G2）：只重排不过滤——dense 阈值仍只作用于检索候选阶段
        //    （见 HybridRetrievalService 类注释）；失败/熔断/关闭时 order 为原序、scores=null。
        //    S37：不再按 char-budget 逐个累加截断（旧实现会把尾部“冻住”），
        //    **池内全部候选都打分**；成本由池深（candidate-factor / max-candidates）控制，
        //    maxRerankCandidates 只作硬上限保护；超限的尾部按原序追加并计数 tailTruncated。
        List<Integer> order = new ArrayList<>(surviving.size());
        List<Double> rerankScores = new ArrayList<>(surviving.size());
        int tailTruncated = 0;
        if (rerankActive && !texts.isEmpty()) {
            int hardCap = Math.max(1, retrievalProperties.getRerank().getMaxRerankCandidates());
            int k = Math.min(surviving.size(), hardCap);
            tailTruncated = surviving.size() - k;
            if (tailTruncated > 0) {
                log.warn("rerank 硬上限截断：候选 {} > maxRerankCandidates={}，尾部 {} 条保持原序（tailTruncated={}）",
                        surviving.size(), hardCap, tailTruncated, tailTruncated);
            }
            long rerankBegin = System.currentTimeMillis();
            RerankService.RerankResult reranked =
                    rerankService.rerank(question.strip(), texts.subList(0, k), policy.rerankEnabled());
            rerankMs = (int) Math.max(0, System.currentTimeMillis() - rerankBegin);
            List<Integer> prefixOrder = reranked.order();
            for (int pos = 0; pos < prefixOrder.size(); pos++) {
                order.add(prefixOrder.get(pos));
                rerankScores.add(reranked.scores() == null ? null : reranked.scores().get(pos));
            }
            for (int i = k; i < surviving.size(); i++) {
                order.add(i);
                rerankScores.add(null);
            }
        } else {
            for (int i = 0; i < surviving.size(); i++) {
                order.add(i);
                rerankScores.add(null);
            }
        }

        // ⑤ 按 rerank 顺序构建结果并截断 topN（rank 连续无空洞）
        List<RecallResult.Hit> hits = new ArrayList<>(Math.min(effectiveTopN, surviving.size()));
        int rank = 1;
        for (int pos = 0; pos < order.size(); pos++) {
            if (rank > effectiveTopN) {
                break;
            }
            Candidate c = surviving.get(order.get(pos));
            Map<String, Object> row = rowsById.get(c.chunkId());
            hits.add(new RecallResult.Hit(
                    rank++,
                    c.score(),
                    ((Number) row.get("doc_id")).longValue(),
                    (String) row.get("filename"),
                    ((Number) row.get("seq")).intValue(),
                    ((Number) row.get("id")).longValue(),
                    (String) row.get("content"),
                    c.source(),
                    c.fusionScore(),
                    rerankScores.get(pos),
                    c.bm25Score()));
        }
        log.info("召回测试 kbId={} queryTopN={} threshold={} mode={} usedHybrid={} rewritten={} candidates={} rerankedCount={} tailTruncated={} validHits={}",
                kbId, effectiveTopN, effectiveThreshold, policy.mode(), usedHybrid,
                queryRewriteApplied,
                surviving.size(), rerankScores.stream().filter(java.util.Objects::nonNull).count(),
                tailTruncated, hits.size());

        // G11a：检索 trace（异步尽力写；失败绝不影响本次返回）
        boolean rerankApplied = rerankScores.stream().anyMatch(java.util.Objects::nonNull);
        Long traceId = recordTrace(kbId, question, effectiveQuery, hits, traceStart,
                rerankMs, rerankApplied, usedHybrid, sessionId);
        int rerankedCount = (int) rerankScores.stream().filter(java.util.Objects::nonNull).count();
        return new RecallResult(effectiveTopN, effectiveThreshold, hits, effectiveQuery, traceId,
                tailTruncated, rerankedCount, rerankApplied,
                actualMode(usedHybrid),
                policy.mode() == RetrievalProperties.Mode.HYBRID && !usedHybrid,
                effectiveQueryRewriteEnabled, queryRewriteApplied);
    }

    /** 实际执行模式（API 与 trace 共用同一表达式）：hybrid 真跑=HYBRID，降级/纯向量=VECTOR。 */
    private static String actualMode(boolean usedHybrid) {
        return usedHybrid ? RetrievalProperties.Mode.HYBRID.name()
                : RetrievalProperties.Mode.VECTOR.name();
    }

    /**
     * 记录 trace（异步尽力写；任何异常都吞掉，绝不影响召回返回）。返回 traceId（失败也返回预生成 id）。
     *
     * <p>{@code usedHybrid} 必须传**实际生效**的模式：mode=hybrid 但 v2 未就绪/检索失败会降级为纯向量，
     * 此时 trace 若仍记 HYBRID，事后按 mode 过滤会误判（S8 验收口径）。</p>
     */
    private Long recordTrace(Long kbId, String question, String effectiveQuery,
                             java.util.List<RecallResult.Hit> hits, long traceStart,
                             int rerankMs, boolean rerankApplied, boolean usedHybrid,
                             String sessionId) {
        try {
            return qaTraceService.record(new QaTraceService.TraceEntry(
                    kbId, currentUid(), sessionId, question == null ? "" : question.strip(), effectiveQuery,
                    actualMode(usedHybrid),
                    rerankApplied, TraceHits.compact(hits, TraceHits.TRACE_CONTENT_MAX_CHARS),
                    (int) Math.max(0, System.currentTimeMillis() - traceStart - rerankMs),
                    rerankMs));
        } catch (Exception e) {
            log.warn("qa_trace 记录失败（不影响召回）reason={}", e.getMessage());
            return null;
        }
    }

    /** 检索候选的统一中间形态（vector/hybrid 两路收敛后共用 DB 联查与排序）。 */
    private record Candidate(long chunkId, double score, String source, Double fusionScore,
                             Double bm25Score) {

        /** 兼容构造（S42 前形态）：无 raw BM25 分。 */
        private Candidate(long chunkId, double score, String source, Double fusionScore) {
            this(chunkId, score, source, fusionScore, null);
        }
    }

    /** 批量取分段及其文档文件名（限定 kb_id：向量层已过滤，此处双保险防越库泄露）。 */
    private Map<Long, Map<String, Object>> loadChunkRows(Long kbId, List<Long> ids) {
        StringBuilder ph = new StringBuilder();
        for (int i = 0; i < ids.size(); i++) {
            ph.append(i == 0 ? "?" : ",?");
        }
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT c.id, c.doc_id, c.seq, c.content, d.filename "
                        + "FROM document_chunk c JOIN document d ON d.id = c.doc_id "
                        + "WHERE d.kb_id = ? AND c.id IN (" + ph + ")",
                appendKbId(ids, kbId));
        Map<Long, Map<String, Object>> out = new HashMap<>();
        for (Map<String, Object> r : rows) {
            out.put(((Number) r.get("id")).longValue(), r);
        }
        return out;
    }

    private Object[] appendKbId(List<Long> ids, Long kbId) {
        Object[] args = new Object[ids.size() + 1];
        args[0] = kbId;
        for (int i = 0; i < ids.size(); i++) {
            args[i + 1] = ids.get(i);
        }
        return args;
    }

    /** 可见性（与 DocumentService.requireVisible 同语义：管理员短路，否则查授权）。 */
    private void requireVisible(Long kbId) {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        boolean isAdmin = auth != null && auth.getAuthorities().stream()
                .anyMatch(a -> "ROLE_ADMIN".equals(a.getAuthority()));
        if (isAdmin) {
            if (kbMapper.selectById(kbId) == null) {
                throw new BizException(404, "知识库不存在");
            }
            return;
        }
        Long uid = auth == null ? null : (Long) auth.getPrincipal();
        Integer n = jdbc.queryForObject(
                "SELECT COUNT(*) FROM kb_authorization WHERE kb_id = ? AND user_id = ?",
                Integer.class, kbId, uid);
        if (n == null || n == 0) {
            throw new BizException(403, "无权限");
        }
    }

    /** 当前登录 uid（trace 归因用；认证主体为 Long）。 */
    private Long currentUid() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        return auth == null ? null : (Long) auth.getPrincipal();
    }
}
