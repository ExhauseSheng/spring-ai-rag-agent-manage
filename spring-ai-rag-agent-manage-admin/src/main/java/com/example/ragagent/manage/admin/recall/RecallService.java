package com.example.ragagent.manage.admin.recall;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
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
import com.example.ragagent.manage.admin.common.LogSafe;
import com.example.ragagent.manage.admin.common.BizException;
import com.example.ragagent.manage.admin.knowledge.KnowledgeBaseMapper;
import com.example.ragagent.manage.admin.knowledge.QaConfigService;
import com.example.ragagent.manage.admin.recall.dto.RecallResult;
import com.example.ragagent.manage.admin.eval.QaTraceService;
import com.example.ragagent.manage.admin.eval.TraceHits;
import com.example.ragagent.manage.admin.retrieval.HybridRetrievalService;
import com.example.ragagent.manage.admin.retrieval.MultiHopDecomposer;
import com.example.ragagent.manage.admin.retrieval.QueryRewriteService;
import com.example.ragagent.manage.admin.retrieval.QuotaMerger;
import com.example.ragagent.manage.admin.retrieval.RetrievalPolicyResolver;
import com.example.ragagent.manage.admin.retrieval.RerankService;
import com.example.ragagent.manage.admin.retrieval.RetrievalProperties;
import com.example.ragagent.manage.admin.retrieval.TableLookupRouter;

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
    private final TableLookupRouter tableLookupRouter;
    private final MultiHopDecomposer multiHopDecomposer;
    private final AdjacentContextAssembler contextAssembler;
    
    public RecallService(VectorStore vectorStore, JdbcTemplate jdbc, KnowledgeBaseMapper kbMapper,
                         QaConfigService qaConfigService, HybridRetrievalService hybridRetrievalService,
                         RetrievalProperties retrievalProperties, RerankService rerankService,
                         QueryRewriteService queryRewriteService, QaTraceService qaTraceService,
                         RetrievalPolicyResolver retrievalPolicyResolver,
                         TableLookupRouter tableLookupRouter,
                         MultiHopDecomposer multiHopDecomposer,
                         AdjacentContextAssembler contextAssembler) {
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
        this.tableLookupRouter = tableLookupRouter;
        this.multiHopDecomposer = multiHopDecomposer;
        this.contextAssembler = contextAssembler;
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
    /**
     * 执行一次召回测试（带会话归因，P1.1-S15 F4）。
     *
     * <p>B1-B：先看是否可分解（规则确定的多跳）——分解时每路走 {@code retrieveOnce}
     * （子路不 rerank、不改写，仍走 A 的 table-route + 题号守卫），全部有命中才配额合并；
     * 任一路异常/部分为空 → 回退原 query；全部分空 → 空结果拒答。最后统一挂 ±3 上下文。</p>
     *
     * @param sessionId 问答路径的真实 sessionId（写入 trace）；recall-test / 评测传 null。
     */
    /** 工具专用：等价检索但**不写 qa_trace**（B6 P1：search_kb 不得把 chunk 原文落 trace）。 */
    public RecallResult recallForTool(Long kbId, String question, int topN, double threshold) {
        requireVisible(kbId);
        if (question == null || question.isBlank()) {
            throw new BizException(400, "请输入问题");
        }
        if (topN < 1 || topN > MAX_TOP_N) {
            throw new BizException(400, "TopN 需在 1~" + MAX_TOP_N + " 之间");
        }
        if (threshold < 0 || threshold > 1) {
            throw new BizException(400, "相似度阈值需在 0~1 之间");
        }
        QaConfigService.Effective cfg = qaConfigService.effective(kbId);
        RetrievalPolicyResolver.Policy policy = retrievalPolicyResolver.resolve(cfg.row());
        return attachContext(retrieveOnce(kbId, cfg, policy, question, topN, threshold, null,
                true, true, false));
    }

    public RecallResult recall(Long kbId, String question, Integer topN, Double threshold,
                               String sessionId) {
        long startedAt = System.currentTimeMillis();
        requireVisible(kbId);
        if (question == null || question.isBlank()) {
            throw new BizException(400, "请输入问题");
        }
        QaConfigService.Effective cfg = qaConfigService.effective(kbId);
        RetrievalPolicyResolver.Policy policy = retrievalPolicyResolver.resolve(cfg.row());
        int effectiveTopN = topN != null ? topN : cfg.topN();
        double effectiveThreshold = threshold != null ? threshold : cfg.threshold();
        if (effectiveTopN < 1 || effectiveTopN > MAX_TOP_N) {
            throw new BizException(400, "TopN 需在 1~" + MAX_TOP_N + " 之间");
        }
        if (effectiveThreshold < 0 || effectiveThreshold > 1) {
            throw new BizException(400, "相似度阈值需在 0~1 之间");
        }

        MultiHopDecomposer.Result decomposition = multiHopDecomposer.decompose(question.strip());
        if (!decomposition.decomposed()) {
            RecallResult single = retrieveOnce(kbId, cfg, policy, question, topN, threshold, sessionId,
                    true, true, true);
            return attachContext(single);
        }

        int subTopK = Math.max(1, Math.min(retrievalProperties.getMultihop().getSubTopK(), MAX_TOP_N));
        RetrievalProperties.Mode subMode = subModeOverride();
        List<RecallResult> subs = new ArrayList<>(decomposition.subQueries().size());
        boolean subException = false;
        List<String> subQueries = decomposition.subQueries();
        for (int subIndex = 0; subIndex < subQueries.size(); subIndex++) {
            String subQuery = subQueries.get(subIndex);
            try {
                subs.add(retrieveOnce(kbId, cfg, policy, subQuery, subTopK, threshold, null,
                        false, false, false, subMode));
            } catch (RuntimeException e) {
                // 安全：子查询原文属客户内容，只记序号/长度/有界原因
                log.warn("子查询检索异常，回退原 query kbId={} subIndex={} subLen={} reason={}",
                        kbId, subIndex, subQuery.length(),
                        LogSafe.reason(LogSafe.SUB_QUERY_FAILED, e));
                subException = true;
                break;
            }
        }
        int subCount = decomposition.subQueries().size();
        if (subException) {
            return fallbackToOriginal(kbId, cfg, policy, question, topN, threshold, sessionId,
                    subCount, "exception", decomposition.rule());
        }
        long nonEmpty = subs.stream().filter(r -> !r.hits().isEmpty()).count();
        if (nonEmpty == 0) {
            // 全部子路为空 → 空 hits 拒答（不回原 query、**不再多跑一次检索**）
            boolean subHybrid = subs.stream().anyMatch(r -> "HYBRID".equals(r.retrievalMode()));
            RecallResult empty = new RecallResult(effectiveTopN, effectiveThreshold, List.of(),
                    question, null, 0, 0, false, actualMode(subHybrid), false, false, false,
                    false, false, true, subCount, "quota", "all-empty");
            log.info("event=multihop kbId={} decomposed=true subQueries={} mergeStrategy=none "
                    + "decompFallback=all-empty subRerank=false subRewrite=false", kbId, subCount);
            return attachContext(withMergedTrace(kbId, question, empty, sessionId, startedAt));
        }
        if (nonEmpty < subs.size()) {
            return fallbackToOriginal(kbId, cfg, policy, question, topN, threshold, sessionId,
                    subCount, "partial", decomposition.rule());
        }
        // 必修 1：原 query 路径也作为一路参与合并（预留席位），保证「合并不伤害原路径」
        RecallResult originalPath = retrieveOnce(kbId, cfg, policy, question, topN, threshold,
                sessionId, true, true, false);
        RecallResult merged = mergeSubResults(subs, originalPath, effectiveTopN,
                effectiveThreshold, question);
        log.info("event=multihop kbId={} decomposed=true subQueries={} mergeStrategy=quota "
                        + "decompFallback=null subRerank=false subRewrite=false hits={}",
                kbId, subCount, merged.hits().size());
        return attachContext(withMergedTrace(kbId, question, merged, sessionId, startedAt));
    }

    /** 子路模式实验臂：INHERIT → null（跟随库策略）；VECTOR/HYBRID → 覆盖。 */
    private RetrievalProperties.Mode subModeOverride() {
        RetrievalProperties.Multihop.SubMode mode = retrievalProperties.getMultihop().getSubMode();
        return switch (mode) {
            case VECTOR -> RetrievalProperties.Mode.VECTOR;
            case HYBRID -> RetrievalProperties.Mode.HYBRID;
            default -> null;
        };
    }

    /** 回退原 query（异常/部分空）：走完整 A 策略（table-route + rerank + 改写）。 */
    private RecallResult fallbackToOriginal(Long kbId, QaConfigService.Effective cfg,
                                            RetrievalPolicyResolver.Policy policy, String question,
                                            Integer topN, Double threshold, String sessionId,
                                            int subCount, String reason, String rule) {
        RecallResult base = retrieveOnce(kbId, cfg, policy, question, topN, threshold, sessionId,
                true, true, true);
        log.info("event=multihop kbId={} decomposed=false subQueries={} rule={} decompFallback={}",
                kbId, subCount, rule, reason);
        return attachContext(base.withDecomposition(false, subCount, null, reason));
    }

    /** 配额合并（子路 + 原路径）；表题标记取「任一子路或原路径」。 */
    private RecallResult mergeSubResults(List<RecallResult> subs, RecallResult originalPath,
                                         int topN, double threshold, String question) {
        List<List<QuotaMerger.Item>> perSub = new ArrayList<>(subs.size());
        Map<Long, RecallResult.Hit> byChunk = new LinkedHashMap<>();
        boolean anyRoute = originalPath.tableRouteApplied();
        boolean anyFallback = originalPath.tableRouteFallback();
        boolean anyHybrid = "HYBRID".equals(originalPath.retrievalMode());
        for (int sub = 0; sub < subs.size(); sub++) {
            RecallResult r = subs.get(sub);
            List<QuotaMerger.Item> items = new ArrayList<>(r.hits().size());
            for (RecallResult.Hit h : r.hits()) {
                items.add(new QuotaMerger.Item(h.chunkId(), h.docId(), h.chunkSeq(), h.score(),
                        h.source(), sub, h.rank() - 1));
                byChunk.putIfAbsent(h.chunkId(), h);
            }
            perSub.add(items);
            anyRoute |= r.tableRouteApplied();
            anyFallback |= r.tableRouteFallback();
            anyHybrid |= "HYBRID".equals(r.retrievalMode());
        }
        int subSeats = 1; // 每路子问题 1 席（B1-B 实际口径：子路各 1 + 原路径 5-n，合计 5）
        int origins = Math.max(0, Math.min(3, retrievalProperties.getMultihop().getOrigSeats()));
        if (subSeats * subs.size() + origins > topN) {
            origins = Math.max(0, topN - subSeats * subs.size());
            log.warn("event=multihop_seats subQueries={} originSeatsClamped={}", subs.size(), origins);
        }
        if (!originalPath.hits().isEmpty()) {
            List<QuotaMerger.Item> origItems = new ArrayList<>(originalPath.hits().size());
            for (RecallResult.Hit h : originalPath.hits()) {
                origItems.add(new QuotaMerger.Item(h.chunkId(), h.docId(), h.chunkSeq(), h.score(),
                        h.source(), subs.size(), h.rank() - 1));
                byChunk.putIfAbsent(h.chunkId(), h);
            }
            perSub.add(origItems);
        }
        boolean diverse = retrievalProperties.getMultihop().getSeatStrategy()
                == RetrievalProperties.Multihop.SeatStrategy.DIVERSE;
        QuotaMerger.Result mergeResult = originalPath.hits().isEmpty()
                ? QuotaMerger.merge(perSub, topN)
                : QuotaMerger.mergeWithSeats(perSub, topN, subSeats, origins, diverse);
        List<RecallResult.Hit> hits = new ArrayList<>(mergeResult.items().size());
        int rank = 1;
        for (QuotaMerger.Item item : mergeResult.items()) {
            RecallResult.Hit origin = byChunk.get(item.chunkId());
            if (origin == null) {
                continue;
            }
            hits.add(origin.withMerge(item.subIndex(), item.rankInSub()).withRank(rank++));
        }
        RecallResult out = new RecallResult(topN, threshold, hits, question, null, 0, 0, false,
                actualMode(anyHybrid), false, false, false, anyRoute, anyFallback,
                true, subs.size(), "quota", null);
        if (mergeResult.docCapRelaxed()) {
            log.info("event=multihop kbId=? merge docCapRelaxed=true（同文档上限末尾放宽补满）");
        }
        return out;
    }

    /** 合并路径单独写一条 trace（子路 writeTrace=false，避免 2–3 条碎片 trace）。 */
    private RecallResult withMergedTrace(Long kbId, String question, RecallResult result,
                                         String sessionId, long startedAt) {
        // P2-4：用真实起始时间，recall_ms 覆盖「子路 + 原路径」两次检索的真实耗时
        Long traceId = recordTrace(kbId, question, question, result.hits(), startedAt, 0, false,
                "HYBRID".equals(result.retrievalMode()), sessionId);
        return result.withTraceId(traceId);
    }

    /** 统一挂 ±3 上下文（context.enabled=false 时原样返回）。 */
    private RecallResult attachContext(RecallResult result) {
        boolean enabled = contextAssembler.isEnabled();
        if (result.hits().isEmpty() || !enabled) {
            // P1-1/P1-2：显式带出开关状态（默认关时 prompt/loose 必须能证明“未启用”）
            return result.withContextEnabled(enabled);
        }
        int cap = contextAssembler.perHitCap(result.hits().size());
        List<RecallResult.Hit> hits = new ArrayList<>(result.hits().size());
        for (RecallResult.Hit h : result.hits()) {
            AdjacentContextAssembler.HitContext ctx = contextAssembler.assemble(
                    h.docId(), h.chunkSeq(), h.content(), h.sourceRef(), cap);
            hits.add(h.withContext(ctx.text(), ctx.chars(), ctx.truncated(),
                    ctx.seqFrom(), ctx.seqTo()));
        }
        return result.withHits(hits).withContextEnabled(true);
    }


    private RecallResult retrieveOnce(Long kbId, QaConfigService.Effective cfg,
                                     RetrievalPolicyResolver.Policy policy, String question,
                                     Integer topN, Double threshold, String sessionId,
                                     boolean allowRerank, boolean allowRewrite,
                                     boolean writeTrace) {
        return retrieveOnce(kbId, cfg, policy, question, topN, threshold, sessionId,
                allowRerank, allowRewrite, writeTrace, null);
    }

    /** 子路实验臂用：{@code modeOverride} 非 null 时覆盖库策略的检索模式（仍不 rerank/不改写）。 */
    private RecallResult retrieveOnce(Long kbId, QaConfigService.Effective cfg,
                                      RetrievalPolicyResolver.Policy policy, String question,
                                      Integer topN, Double threshold, String sessionId,
                                      boolean allowRerank, boolean allowRewrite,
                                      boolean writeTrace, RetrievalProperties.Mode modeOverride) {
        int effectiveTopN = topN != null ? topN : cfg.topN();
        double effectiveThreshold = threshold != null ? threshold : cfg.threshold();

        // B1-A：查表题路由（只命中题改走 hybrid，同时关掉该题的 rerank/改写）。
        // 开关默认 OFF，评测臂显式开；非命中题与改造前逐字节等价。
        TableLookupRouter.Route route = tableLookupRouter.route(question);
        boolean routeApplied = route.applied();
        RetrievalProperties.Mode effectiveMode = routeApplied
                ? RetrievalProperties.Mode.HYBRID
                : (modeOverride != null ? modeOverride : policy.mode());
        boolean effectiveRerankEnabled = routeApplied ? false : (allowRerank && policy.rerankEnabled());

        // G3：检索前置 Query 改写（失败/超时/空返回自动回退原 query，绝不 500）；
        // 改写结果仅用于检索，rerank 仍按用户原问题判断相关性（更贴近真实意图）。
        boolean effectiveQueryRewriteEnabled = routeApplied ? false : (allowRewrite && policy.queryRewriteEnabled());
        String effectiveQuery = queryRewriteService.rewrite(question.strip(), effectiveQueryRewriteEnabled);
        boolean queryRewriteApplied = !effectiveQuery.equals(question.strip());

        long traceStart = System.currentTimeMillis();
        int rerankMs = 0;

        // 候选深度与 rerank 解耦（批 2）：显式 candidate-depth 优先（0=未配置，保持旧语义）。
        // 未配置时仍按 P1.1-S7：只有 rerank「真正可用」才放大深池；关闭或熔断打开时回落浅池
        // topN——否则 rerank 不可用会退化成"无 rerank 的深池 RRF"，实测 Recall@5 0.72→0.52。
        boolean rerankActive = effectiveRerankEnabled && !rerankService.isCircuitOpen();
        int configuredDepth = retrievalProperties.getCandidateDepth();
        int candidateLimit;
        if (configuredDepth > 0) {
            // 深池 + 不重排可由配置直接表达（不再依赖 identity stub）
            candidateLimit = Math.max(effectiveTopN, Math.min(configuredDepth, MAX_CANDIDATE_DEPTH));
        } else if (rerankActive) {
            candidateLimit = Math.max(effectiveTopN, Math.min(
                    Math.min(retrievalProperties.getRerank().getMaxCandidates(), MAX_CANDIDATE_DEPTH),
                    effectiveTopN * retrievalProperties.getCandidateFactor()));
        } else {
            candidateLimit = effectiveTopN;
        }

        // ① 检索：hybrid 模式优先走 v2（dense+BM25+RRF）；失败自动降级纯向量（不许 500）。
        //    B1-A：路由命中的表题即使库配 vector 也走 hybrid；hybrid 异常/空一律回退 vector。
        List<Candidate> candidates = null;
        boolean usedHybrid = false;
        boolean routeFallback = false;
        if (effectiveMode == RetrievalProperties.Mode.HYBRID) {
            try {
                candidates = hybridCandidates(kbId, effectiveQuery, candidateLimit, effectiveThreshold);
                usedHybrid = true;
            } catch (Exception e) {
                log.warn("hybrid 检索失败，降级纯向量 kbId={} reason={}", kbId,
                    LogSafe.reason(LogSafe.HYBRID_UNAVAILABLE, e));
            }
            if (routeApplied && (candidates == null || candidates.isEmpty())) {
                // 表题不许因为「hybrid 没命中」就返回空：回退纯向量再取一次
                routeFallback = true;
                usedHybrid = false;
                candidates = null;
            }
        }

        if (candidates == null) {
            // ①' 纯向量路径（vector 模式 / hybrid 降级 / 表题回退；与既有行为完全一致）
            candidates = vectorCandidates(kbId, effectiveQuery, candidateLimit, effectiveThreshold);
        }
        if (routeApplied) {
            log.info("event=table_route kbId={} applied={} fallback={} pattern={} usedHybrid={} mode={}",
                    kbId, true, routeFallback, route.pattern(), usedHybrid, actualMode(usedHybrid));
        }
        if (candidates.isEmpty()) {
            // F3：hybrid 成功但两路皆空时也要记真实模式（usedHybrid），
            // 否则按 mode=hybrid 过滤会漏掉「hybrid 真跑了但没命中」的样本。
            return new RecallResult(effectiveTopN, effectiveThreshold, List.of(), effectiveQuery,
                        (writeTrace ? recordTrace(kbId, question, effectiveQuery, List.of(), traceStart, 0, false,
                                usedHybrid, sessionId) : null), 0, 0, false,
                        actualMode(usedHybrid),
                        policy.mode() == RetrievalProperties.Mode.HYBRID && !usedHybrid,
                        effectiveQueryRewriteEnabled, queryRewriteApplied, routeApplied, routeFallback);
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

        // ③' B1-A：路由题 hybrid 命中全是已删残留（库内查不到）→ 用纯向量候选再联查一次。
        //     仍然全 stale 就正常空结果（不 500、不伪造命中）。
        if (surviving.isEmpty() && routeApplied && !routeFallback) {
            routeFallback = true;
            usedHybrid = false;
            candidates = vectorCandidates(kbId, effectiveQuery, candidateLimit, effectiveThreshold);
            if (!candidates.isEmpty()) {
                hitIds = new ArrayList<>();
                for (Candidate c : candidates) {
                    hitIds.add(c.chunkId());
                }
                rowsById = loadChunkRows(kbId, hitIds);
                surviving = new ArrayList<>(candidates.size());
                texts = new ArrayList<>(candidates.size());
                for (Candidate c : candidates) {
                    Map<String, Object> row = rowsById.get(c.chunkId());
                    if (row == null) {
                        continue;
                    }
                    surviving.add(c);
                    texts.add((String) row.get("content"));
                }
            }
            log.info("event=table_route kbId={} applied=true fallback=true reason=all-stale usedHybrid=false",
                    kbId);
        }

        // B1-A 守卫（深审 P2）：第N题类路由必须有题号证据，否则视为空结果。
        // BM25 不受 threshold 限制 ⇒「第 99 题答案」这类不存在的题号会“看起来有命中”；
        // 无任何题号证据就清空候选（不回 vector、不 500、不改 fallback 标志）。
        if (routeApplied && TableLookupRouter.PATTERN_NUMBERED_LOOKUP.equals(route.pattern())
                && !surviving.isEmpty()) {
            List<Integer> askedNumbers = TableLookupRouter.questionNumbers(question);
            boolean proven = false;
            for (Candidate c : surviving) {
                Map<String, Object> row = rowsById.get(c.chunkId());
                String content = row == null ? null : (String) row.get("content");
                for (Integer number : askedNumbers) {
                    if (TableLookupRouter.hasNumberEvidence(content, number)) {
                        proven = true;
                        break;
                    }
                }
                if (proven) {
                    break;
                }
            }
            if (!proven) {
                surviving.clear();
                texts.clear();
                // 安全：题号列表也是用户问题内容，只记计数（不落 numbers=[...]）
                log.warn("event=table_route kbId={} applied=true guard=no-question-number "
                                + "numberCount={}", kbId, askedNumbers.size());
            }
        }

        // ④ rerank 重排（G2）：只重排不过滤——dense 阈值仍只作用于检索候选阶段
        //    （见 HybridRetrievalService 类注释）；失败/熔断/关闭时 order 为原序、scores=null。
        //    S37：不再按 char-budget 截断（char-budget 已废弃，不参与"谁被重排"）；
        //    成本只由显式 max-rerank-candidates 决定（≤池深）。批 2：被该上限截掉的尾部
        //    默认仍按老行为原序追加（tail-strategy=append，默认零变化）；显式配置
        //    normalized 时才用"同尺度归一"统一排序，尾部可凭检索分翻上来。见 mergeTruncatedTail。
        List<Integer> order = new ArrayList<>(surviving.size());
        List<Double> rerankScores = new ArrayList<>(surviving.size());
        int tailTruncated = 0;
        if (rerankActive && !texts.isEmpty()) {
            int hardCap = Math.max(1, retrievalProperties.getRerank().getMaxRerankCandidates());
            int k = Math.min(surviving.size(), hardCap);
            tailTruncated = surviving.size() - k;
            if (tailTruncated > 0) {
                log.warn("rerank 硬上限截断：候选 {} > maxRerankCandidates={}，尾部 {} 条（tail-strategy={}，tailTruncated={}）",
                        surviving.size(), hardCap, tailTruncated,
                        retrievalProperties.getRerank().getTailStrategy(), tailTruncated);
            }
            long rerankBegin = System.currentTimeMillis();
            RerankService.RerankResult reranked =
                    rerankService.rerank(question.strip(), texts.subList(0, k), policy.rerankEnabled());
            rerankMs = (int) Math.max(0, System.currentTimeMillis() - rerankBegin);
            List<Integer> prefixOrder = reranked.order();
            boolean normalizeTail = retrievalProperties.getRerank().getTailStrategy()
                    == RetrievalProperties.Rerank.TailStrategy.NORMALIZED;
            if (tailTruncated > 0 && normalizeTail && reranked.applied() && reranked.scores() != null) {
                mergeTruncatedTail(surviving, prefixOrder, reranked.scores(), order, rerankScores);
            } else {
                // 未截断 / rerank 降级（applied=false）：与既有行为逐元素一致
                for (int pos = 0; pos < prefixOrder.size(); pos++) {
                    order.add(prefixOrder.get(pos));
                    rerankScores.add(reranked.scores() == null ? null : reranked.scores().get(pos));
                }
                for (int i = prefixOrder.size(); i < surviving.size(); i++) {
                    order.add(i);
                    rerankScores.add(null);
                }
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
                    c.bm25Score(),
                    0, -1, (String) row.get("source_ref"), null, 0, false, null, null));
        }
        log.info("召回测试 kbId={} queryTopN={} threshold={} mode={} usedHybrid={} rewritten={} candidates={} rerankedCount={} tailTruncated={} validHits={}",
                kbId, effectiveTopN, effectiveThreshold, actualMode(usedHybrid), usedHybrid,
                queryRewriteApplied,
                surviving.size(), rerankScores.stream().filter(java.util.Objects::nonNull).count(),
                tailTruncated, hits.size());

        // G11a：检索 trace（异步尽力写；失败绝不影响本次返回）
        boolean rerankApplied = rerankScores.stream().anyMatch(java.util.Objects::nonNull);
        Long traceId = writeTrace ? recordTrace(kbId, question, effectiveQuery, hits, traceStart,
                rerankMs, rerankApplied, usedHybrid, sessionId) : null;
        int rerankedCount = (int) rerankScores.stream().filter(java.util.Objects::nonNull).count();
        return new RecallResult(effectiveTopN, effectiveThreshold, hits, effectiveQuery, traceId,
                tailTruncated, rerankedCount, rerankApplied,
                actualMode(usedHybrid),
                policy.mode() == RetrievalProperties.Mode.HYBRID && !usedHybrid,
                effectiveQueryRewriteEnabled, queryRewriteApplied, routeApplied, routeFallback);
    }

    /**
     * hybrid 候选（v2：dense+BM25+RRF）。异常由调用方兜（回退纯向量，不许 500）。
     *
     * <p>展示口径：命中在 dense 路时展示其 COSINE 相似度（与 vector 模式同量纲）；
     * 纯 BM25 命中无向量分，展示 RRF 融合分（小数值）——{@code source} 区分来源。</p>
     */
    private List<Candidate> hybridCandidates(Long kbId, String query, int candidateLimit,
                                             double threshold) {
        List<HybridRetrievalService.HybridHit> hybridHits =
                hybridRetrievalService.search(kbId, query, candidateLimit, threshold);
        List<Candidate> out = new ArrayList<>(hybridHits.size());
        for (HybridRetrievalService.HybridHit h : hybridHits) {
            double display = h.denseScore() != null ? h.denseScore() : h.fusedScore();
            out.add(new Candidate(h.chunkId(), display, h.source(), h.fusedScore(), h.bm25Score()));
        }
        return out;
    }

    /** 纯向量候选；向量服务不可用 → 503（既有契约，调用方不吞）。 */
    private List<Candidate> vectorCandidates(Long kbId, String query, int candidateLimit,
                                             double threshold) {
        List<Document> raw;
        try {
            raw = vectorStore.similaritySearch(
                    VectorSyncService.searchRequest(query, candidateLimit, threshold, kbId));
        } catch (Exception e) {
            log.error("召回检索失败 kbId={} reason={}", kbId, LogSafe.reason(LogSafe.VECTOR_SEARCH_FAILED, e));
            throw new BizException(503, "召回服务不可用（向量模型未就绪），请稍后重试");
        }
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        List<Candidate> out = new ArrayList<>(raw.size());
        for (Document d : raw) {
            double score = d.getScore() == null ? 0.0 : d.getScore();
            if (score < threshold) {
                continue; // 兜底：即便存储层未应用阈值，此处也按阈值过滤
            }
            try {
                out.add(new Candidate(Long.valueOf(d.getId()), score, "vector", null, null));
            } catch (NumberFormatException ignored) {
                // 非本系统写入的向量 id（如历史实验集合混入）直接跳过
            }
        }
        return out;
    }

    /**
     * {@code rerank.tail-strategy=normalized} 时的同尺度合并（批 2，opt-in）：
     * 被硬上限截断的尾部不再"原序沉底"。
     *
     * <p>重排前缀用 rerank 原始分在<b>本次前缀内</b>做 min-max 归一；未重排尾部用检索分
     * 本身（dense COSINE / RRF 融合分，天然落在 [0,1]）——两者统一到 [0,1] 后降序排序，
     * 同分保留原检索序。这样 rerank 第 1 名恒为 1.0，仍压过所有未重排候选；而被 rerank
     * 打了低分（归一后接近 0）的前缀候选，不会再因为"在预算内"就永久压住尾部。
     * 未重排候选对外仍输出 {@code rerankScore=null}（不虚报 rerankedCount / rerankApplied），
     * 但**排序位置由同尺度检索分参与决定**。</p>
     *
     * <p><b>为什么默认不开</b>：min-max 在多条前缀里必然产生一个 0.0 —— 每次都会有
     * 一条<b>已重排</b>候选被压到所有未重排候选之后，是结构性行为变更（属待 eval 决策），
     * 因此默认 {@code append} 保持主干语义，本策略必须显式 opt-in。</p>
     *
     * <p><b>边界</b>：只解决"被截断 = 永久沉底"，不改变前缀内部已完成的 rerank 判断
     *（rerank 误判的候选仍按原误判排序，不会被这套归一化"救回来"）；两边无区分度时
     * 归一值取 0.5 中性分，不会凭空制造高低。</p>
     */
    private static void mergeTruncatedTail(List<Candidate> surviving, List<Integer> prefixOrder,
                                           List<Double> rerankRaw, List<Integer> order,
                                           List<Double> rerankScores) {
        int n = surviving.size();
        double[] comparable = new double[n];
        Double[] display = new Double[n];
        boolean[] scored = new boolean[n];

        double rMin = Double.POSITIVE_INFINITY;
        double rMax = Double.NEGATIVE_INFINITY;
        for (int pos = 0; pos < prefixOrder.size(); pos++) {
            double s = rerankRaw.get(pos);
            rMin = Math.min(rMin, s);
            rMax = Math.max(rMax, s);
        }
        for (int pos = 0; pos < prefixOrder.size(); pos++) {
            int idx = prefixOrder.get(pos);
            double s = rerankRaw.get(pos);
            comparable[idx] = normalize(s, rMin, rMax);
            display[idx] = s;
            scored[idx] = true;
        }

        // 尾部检索分本身就是 [0,1] 量纲（dense COSINE / RRF），与归一后的 rerank 分同尺度；
        // 只做 [0,1] 截断保护，防止非本项目写入的异常分数把排序打乱。
        for (int i = 0; i < n; i++) {
            if (!scored[i]) {
                double s = surviving.get(i).score();
                comparable[i] = Math.max(0.0, Math.min(1.0, s));
            }
        }

        List<Integer> indexes = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            indexes.add(i);
        }
        indexes.sort((a, b) -> {
            int byScore = Double.compare(comparable[b], comparable[a]);
            return byScore != 0 ? byScore : Integer.compare(a, b); // 同分保持原检索序
        });
        for (int idx : indexes) {
            order.add(idx);
            rerankScores.add(display[idx]);
        }
    }

    /** min-max 归一；区间为 0 时返回 0.5（无区分度 = 中性，不制造排序）。 */
    private static double normalize(double value, double min, double max) {
        if (!(max > min)) {
            return 0.5;
        }
        return (value - min) / (max - min);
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
            log.warn("qa_trace 记录失败（不影响召回）reason={}", LogSafe.reason(LogSafe.TRACE_WRITE_FAILED, e));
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
                "SELECT c.id, c.doc_id, c.seq, c.content, c.source_ref, d.filename "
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
