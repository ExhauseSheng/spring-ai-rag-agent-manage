package com.example.ragagent.manage.admin.recall.dto;

import java.util.List;

/**
 * 召回测试出参（功能设计 4.4 结果区列：排名/分数/来源文档/分段序号/内容）。
 *
 * @param topN     本次实际生效的取回条数（临时参数回落后的值，前端展示用）
 * @param threshold 本次实际生效的阈值
 * @param hits     命中列表（按分数降序，rank 从 1 起；空 = 无命中空态）
 * @param effectiveQuery 实际用于检索的 query（P1.1 G3 新增；改写关闭/失败/短路时等于原问题）
 * @param traceId  本次检索的 qa_trace id（P1.1 G11a 新增；问答路径用它回填 usage_id，可能为 null）
 * @param tailTruncated rerank 硬上限截断的尾部候选数（P1.2-S37；0 = 全池参与打分）
 * @param rerankedCount 实际打分候选数（rerank 未生效=0）
 * @param rerankApplied rerank 是否真正生效
 * @param retrievalMode **实际执行路径**（与 qa_retrieval_trace.retrieval_mode 同表达式）：
 *                      HYBRID / VECTOR；不是配置值
 * @param modeDegraded 配置为 hybrid 但因 v2 未就绪/失败降级为纯向量（仅此时 true）
 * @param effectiveQueryRewriteEnabled 本人查询改写的**实际生效开关**（KB 三态 > 全局；B1 新增）
 * @param queryRewriteApplied 本次是否真的发生了改写（effectiveQuery != 原问题；短路/失败/关闭时 false）
 * @param tableRouteApplied B1-A 新增：该问题是否命中查表题路由（命中 ⇒ 本应以 hybrid 检索）
 * @param tableRouteFallback B1-A 新增：命中路由但因 hybrid 异常/空/全 stale 回退纯向量
 */
public record RecallResult(int topN, double threshold, List<Hit> hits, String effectiveQuery,
                           Long traceId, int tailTruncated,
                           int rerankedCount, boolean rerankApplied, String retrievalMode,
                           boolean modeDegraded, boolean effectiveQueryRewriteEnabled,
                           boolean queryRewriteApplied, boolean tableRouteApplied,
                           boolean tableRouteFallback) {

    /** 兼容构造（B1-A 前形态）：路由字段默认 false。 */
    public RecallResult(int topN, double threshold, List<Hit> hits, String effectiveQuery,
                        Long traceId, int tailTruncated, int rerankedCount, boolean rerankApplied,
                        String retrievalMode, boolean modeDegraded,
                        boolean effectiveQueryRewriteEnabled, boolean queryRewriteApplied) {
        this(topN, threshold, hits, effectiveQuery, traceId, tailTruncated, rerankedCount,
                rerankApplied, retrievalMode, modeDegraded, effectiveQueryRewriteEnabled,
                queryRewriteApplied, false, false);
    }

    /**
     * 兼容构造（S44 前形态）：新增字段默认 0/false/null。仅为旧调用方编译兼容保留，
     * {@code retrievalMode} 置 null；<b>主链路禁用</b>，新代码用带
     * {@code rerankedCount/rerankApplied/retrievalMode/modeDegraded} 的构造。
     */
    @Deprecated
    public RecallResult(int topN, double threshold, List<Hit> hits, String effectiveQuery,
                        Long traceId, int tailTruncated) {
        this(topN, threshold, hits, effectiveQuery, traceId, tailTruncated, 0, false, null,
                false, false, false, false, false);
    }

    /** 兼容构造（P1.1 形态）：tailTruncated=0。 */
    public RecallResult(int topN, double threshold, List<Hit> hits, String effectiveQuery, Long traceId) {
        this(topN, threshold, hits, effectiveQuery, traceId, 0);
    }

    /** 兼容构造（G3 形态）：traceId=null。 */
    public RecallResult(int topN, double threshold, List<Hit> hits, String effectiveQuery) {
        this(topN, threshold, hits, effectiveQuery, null, 0);
    }

    /** 兼容构造（G3 前形态）：effectiveQuery/traceId=null。 */
    public RecallResult(int topN, double threshold, List<Hit> hits) {
        this(topN, threshold, hits, null, null, 0);
    }

    /**
     * 单条命中。
     *
     * @param rank        排名（1 起，过滤已删分段后重排）
     * @param score       相似度分数（vector 模式：COSINE 0~1；hybrid 模式：命中在 dense
     *                    路时为其 COSINE 分，纯 BM25 命中时为融合分小数）
     * @param docId       来源文档 id
     * @param filename    来源文档名（DB 联查权威值）
     * @param chunkSeq    分段序号（DB 联查权威值）
     * @param chunkId     分段 id（前端"查看原文"定位用）
     * @param content     分段内容（DB 权威值——即使向量残留旧文，展示也以库内为准）
     * @param source      命中来源（P1.1 G1 新增，兼容字段）：vector（纯向量模式）/
     *                    dense（仅向量路命中）/ bm25（仅关键词路命中）/ hybrid（两路都命中）
     * @param fusionScore RRF 融合分（仅 hybrid 模式非空；vector 模式为 null）
     * @param rerankScore rerank 模型分（P1.1 G2 新增；rerank 关闭/降级时为 null，越高越相关）
     */
    public record Hit(int rank, double score, Long docId, String filename,
                      int chunkSeq, Long chunkId, String content,
                      String source, Double fusionScore, Double rerankScore,
                      Double bm25Score) {

        /** 兼容构造（S42 前形态）：无 raw BM25 分。 */
        public Hit(int rank, double score, Long docId, String filename, int chunkSeq, Long chunkId,
                   String content, String source, Double fusionScore, Double rerankScore) {
            this(rank, score, docId, filename, chunkSeq, chunkId, content,
                    source, fusionScore, rerankScore, null);
        }

        /** 兼容构造（G1 形态）：rerankScore=null。 */
        public Hit(int rank, double score, Long docId, String filename,
                   int chunkSeq, Long chunkId, String content,
                   String source, Double fusionScore) {
            this(rank, score, docId, filename, chunkSeq, chunkId, content, source, fusionScore, null, null);
        }

        /** 兼容构造（P0 形态）：source=vector、fusionScore/rerankScore=null。 */
        public Hit(int rank, double score, Long docId, String filename,
                   int chunkSeq, Long chunkId, String content) {
            this(rank, score, docId, filename, chunkSeq, chunkId, content, "vector", null, null, null);
        }
    }
}