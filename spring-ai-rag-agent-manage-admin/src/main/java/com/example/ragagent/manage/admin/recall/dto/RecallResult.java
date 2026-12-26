package com.example.ragagent.manage.admin.recall.dto;

import java.util.List;

/**
 * 召回测试出参（功能设计 4.4 结果区列：排名/分数/来源文档/分段序号/内容）。
 *
 * @param topN     本次实际生效的取回条数（临时参数回落后的值，前端展示用）
 * @param threshold 本次实际生效的阈值
 * @param hits     命中列表（按分数降序，rank 从 1 起；空 = 无命中空态）
 * @param effectiveQuery 实际用于检索的 query（G3；改写关闭/失败/短路时等于原问题；分解时等于原问题）
 * @param traceId  本次检索的 qa_trace id（G11a；可能为 null）
 * @param tailTruncated rerank 硬上限截断的尾部候选数（S37）
 * @param rerankedCount 实际打分候选数（rerank 未生效=0）
 * @param rerankApplied rerank 是否真正生效
 * @param retrievalMode 实际执行路径：HYBRID / VECTOR（不是配置值）
 * @param modeDegraded 配置 hybrid 但因 v2 未就绪/失败降级为纯向量
 * @param effectiveQueryRewriteEnabled 本次改写的实际生效开关
 * @param queryRewriteApplied 本次是否真的发生了改写
 * @param tableRouteApplied 查表题路由是否命中
 * @param tableRouteFallback 命中路由但因 hybrid 异常/空/全 stale 回退纯向量
 * @param decomposed    B1-B：是否走了多跳分解合并
 * @param subQueryCount B1-B：子问题数（未分解=0）
 * @param mergeStrategy B1-B：合并策略（{@code quota}；未合并=null）
 * @param decompFallback B1-B：分解回退原因（exception/partial/all-empty/null）
 * @param contextEnabled B1-B：本次是否启用了 ±3 上下文（prompt 与 eval loose 据此判断口径；
 *                       **默认关时必须是 false**，否则 prompt/loose 无法证明“未启用”）
 */
public record RecallResult(int topN, double threshold, List<Hit> hits, String effectiveQuery,
                           Long traceId, int tailTruncated,
                           int rerankedCount, boolean rerankApplied, String retrievalMode,
                           boolean modeDegraded, boolean effectiveQueryRewriteEnabled,
                           boolean queryRewriteApplied, boolean tableRouteApplied,
                           boolean tableRouteFallback, boolean decomposed, int subQueryCount,
                           String mergeStrategy, String decompFallback, boolean contextEnabled) {

    /** 兼容构造（B1-B 修复前形态）：contextEnabled=false。 */
    public RecallResult(int topN, double threshold, List<Hit> hits, String effectiveQuery,
                        Long traceId, int tailTruncated, int rerankedCount, boolean rerankApplied,
                        String retrievalMode, boolean modeDegraded,
                        boolean effectiveQueryRewriteEnabled, boolean queryRewriteApplied,
                        boolean tableRouteApplied, boolean tableRouteFallback, boolean decomposed,
                        int subQueryCount, String mergeStrategy, String decompFallback) {
        this(topN, threshold, hits, effectiveQuery, traceId, tailTruncated, rerankedCount,
                rerankApplied, retrievalMode, modeDegraded, effectiveQueryRewriteEnabled,
                queryRewriteApplied, tableRouteApplied, tableRouteFallback, decomposed,
                subQueryCount, mergeStrategy, decompFallback, false);
    }

    /** 兼容构造（B1-A 形态）：分解/上下文字段默认。 */
    public RecallResult(int topN, double threshold, List<Hit> hits, String effectiveQuery,
                        Long traceId, int tailTruncated, int rerankedCount, boolean rerankApplied,
                        String retrievalMode, boolean modeDegraded,
                        boolean effectiveQueryRewriteEnabled, boolean queryRewriteApplied,
                        boolean tableRouteApplied, boolean tableRouteFallback) {
        this(topN, threshold, hits, effectiveQuery, traceId, tailTruncated, rerankedCount,
                rerankApplied, retrievalMode, modeDegraded, effectiveQueryRewriteEnabled,
                queryRewriteApplied, tableRouteApplied, tableRouteFallback, false, 0, null, null);
    }

    /** 兼容构造（无分解/路由字段）。 */
    public RecallResult(int topN, double threshold, List<Hit> hits, String effectiveQuery,
                        Long traceId, int tailTruncated, int rerankedCount, boolean rerankApplied,
                        String retrievalMode, boolean modeDegraded,
                        boolean effectiveQueryRewriteEnabled, boolean queryRewriteApplied) {
        this(topN, threshold, hits, effectiveQuery, traceId, tailTruncated, rerankedCount,
                rerankApplied, retrievalMode, modeDegraded, effectiveQueryRewriteEnabled,
                queryRewriteApplied, false, false);
    }

    /** 兼容构造（S44 前形态）。 */
    @Deprecated
    public RecallResult(int topN, double threshold, List<Hit> hits, String effectiveQuery,
                        Long traceId, int tailTruncated) {
        this(topN, threshold, hits, effectiveQuery, traceId, tailTruncated, 0, false, null,
                false, false, false, false, false);
    }

    /** 兼容构造（P1.1 形态）。 */
    public RecallResult(int topN, double threshold, List<Hit> hits, String effectiveQuery, Long traceId) {
        this(topN, threshold, hits, effectiveQuery, traceId, 0);
    }

    /** 兼容构造（G3 形态）。 */
    public RecallResult(int topN, double threshold, List<Hit> hits, String effectiveQuery) {
        this(topN, threshold, hits, effectiveQuery, null, 0);
    }

    /** 兼容构造（G3 前形态）。 */
    public RecallResult(int topN, double threshold, List<Hit> hits) {
        this(topN, threshold, hits, null, null, 0);
    }

    /** 换 hits（上下文/合并后重建），其余字段不变。 */
    public RecallResult withHits(List<Hit> newHits) {
        return new RecallResult(topN, threshold, newHits, effectiveQuery, traceId, tailTruncated,
                rerankedCount, rerankApplied, retrievalMode, modeDegraded,
                effectiveQueryRewriteEnabled, queryRewriteApplied, tableRouteApplied,
                tableRouteFallback, decomposed, subQueryCount, mergeStrategy, decompFallback,
                contextEnabled);
    }

    /** 打上分解/合并标记（出参用；trace 形状不变，meta 只进日志）。 */
    public RecallResult withDecomposition(boolean newDecomposed, int newSubQueryCount,
                                          String newMergeStrategy, String newDecompFallback) {
        return new RecallResult(topN, threshold, hits, effectiveQuery, traceId, tailTruncated,
                rerankedCount, rerankApplied, retrievalMode, modeDegraded,
                effectiveQueryRewriteEnabled, queryRewriteApplied, tableRouteApplied,
                tableRouteFallback, newDecomposed, newSubQueryCount, newMergeStrategy,
                newDecompFallback, contextEnabled);
    }

    /** 换 traceId（合并路径单独写 trace 时用）。 */
    public RecallResult withTraceId(Long newTraceId) {
        return new RecallResult(topN, threshold, hits, effectiveQuery, newTraceId, tailTruncated,
                rerankedCount, rerankApplied, retrievalMode, modeDegraded,
                effectiveQueryRewriteEnabled, queryRewriteApplied, tableRouteApplied,
                tableRouteFallback, decomposed, subQueryCount, mergeStrategy, decompFallback,
                contextEnabled);
    }

    /** 标记本次召回是否启用了 ±3 上下文（prompt 与 eval/gate loose 都据此判断口径）。 */
    public RecallResult withContextEnabled(boolean enabled) {
        return new RecallResult(topN, threshold, hits, effectiveQuery, traceId, tailTruncated,
                rerankedCount, rerankApplied, retrievalMode, modeDegraded,
                effectiveQueryRewriteEnabled, queryRewriteApplied, tableRouteApplied,
                tableRouteFallback, decomposed, subQueryCount, mergeStrategy, decompFallback, enabled);
    }

    /**
     * 单条命中。
     *
     * @param rank        排名（1 起）
     * @param score       相似度分数
     * @param docId       来源文档 id
     * @param filename    来源文档名（DB 联查权威值）
     * @param chunkSeq    分段序号（DB 联查权威值）
     * @param chunkId     分段 id
     * @param content     分段内容（DB 权威值）
     * @param source      命中来源：vector / dense / bm25 / hybrid
     * @param fusionScore RRF 融合分（hybrid 非空）
     * @param rerankScore rerank 模型分（rerank 关闭/降级为 null）
     * @param subQueryIndex B1-B：来自第几路子问题（0 起）
     * @param mergeRank    B1-B：配额合并前的子路内名次（0 起）
     * @param sourceRef    B1-B：central chunk 的来源位置（页码/标题链）
     * @param contextText  B1-B：真实 ±3 邻接上下文（关闭时 = content）
     * @param contextChars 上下文长度
     * @param contextTruncated 上下文是否被预算截断
     * @param contextSeqFrom 上下文覆盖的起始 seq（关闭时 null）
     * @param contextSeqTo   上下文覆盖的结束 seq（关闭时 null）
     */
    public record Hit(int rank, double score, Long docId, String filename,
                      int chunkSeq, Long chunkId, String content,
                      String source, Double fusionScore, Double rerankScore,
                      Double bm25Score, int subQueryIndex, int mergeRank, String sourceRef,
                      String contextText, int contextChars, boolean contextTruncated,
                      Integer contextSeqFrom, Integer contextSeqTo) {

        /** 紧凑构造：context 缺省 = content；mergeRank 缺省 = rank-1。 */
        public Hit {
            if (contextText == null) {
                contextText = content == null ? "" : content;
                contextChars = contextText.length();
            }
            if (mergeRank < 0) {
                mergeRank = rank - 1;
            }
        }

        /** 打上上下文（Assembler 结果，含覆盖 seq 范围）。 */
        public Hit withContext(String text, int chars, boolean truncated,
                               Integer seqFrom, Integer seqTo) {
            return new Hit(rank, score, docId, filename, chunkSeq, chunkId, content, source,
                    fusionScore, rerankScore, bm25Score, subQueryIndex, mergeRank, sourceRef,
                    text, chars, truncated, seqFrom, seqTo);
        }

        /** 打上合并来源（子路序 + 子路内名次）。 */
        public Hit withMerge(int newSubQueryIndex, int newMergeRank) {
            return new Hit(rank, score, docId, filename, chunkSeq, chunkId, content, source,
                    fusionScore, rerankScore, bm25Score, newSubQueryIndex, newMergeRank, sourceRef,
                    contextText, contextChars, contextTruncated, contextSeqFrom, contextSeqTo);
        }

        /** 打上来源位置。 */
        public Hit withSourceRef(String newSourceRef) {
            return new Hit(rank, score, docId, filename, chunkSeq, chunkId, content, source,
                    fusionScore, rerankScore, bm25Score, subQueryIndex, mergeRank, newSourceRef,
                    contextText, contextChars, contextTruncated, contextSeqFrom, contextSeqTo);
        }

        /** 换 rank（合并后重编号）。 */
        public Hit withRank(int newRank) {
            return new Hit(newRank, score, docId, filename, chunkSeq, chunkId, content, source,
                    fusionScore, rerankScore, bm25Score, subQueryIndex, mergeRank, sourceRef,
                    contextText, contextChars, contextTruncated, contextSeqFrom, contextSeqTo);
        }

        /** 兼容构造（B1-B 前形态）：11 参（含 bm25Score），上下文回指默认空。 */
        public Hit(int rank, double score, Long docId, String filename, int chunkSeq, Long chunkId,
                   String content, String source, Double fusionScore, Double rerankScore,
                   Double bm25Score) {
            this(rank, score, docId, filename, chunkSeq, chunkId, content, source, fusionScore,
                    rerankScore, bm25Score, 0, rank - 1, null, null, 0, false, null, null);
        }

        /** 兼容构造（S42 前形态）：无 raw BM25 分。 */
        public Hit(int rank, double score, Long docId, String filename, int chunkSeq, Long chunkId,
                   String content, String source, Double fusionScore, Double rerankScore) {
            this(rank, score, docId, filename, chunkSeq, chunkId, content,
                    source, fusionScore, rerankScore, null, 0, rank - 1, null, null, 0, false,
                    null, null);
        }

        /** 兼容构造（G1 形态）：rerankScore=null。 */
        public Hit(int rank, double score, Long docId, String filename,
                   int chunkSeq, Long chunkId, String content,
                   String source, Double fusionScore) {
            this(rank, score, docId, filename, chunkSeq, chunkId, content, source, fusionScore, null);
        }

        /** 兼容构造（P0 形态）：source=vector、fusionScore/rerankScore=null。 */
        public Hit(int rank, double score, Long docId, String filename,
                   int chunkSeq, Long chunkId, String content) {
            this(rank, score, docId, filename, chunkSeq, chunkId, content, "vector", null, null);
        }
    }
}