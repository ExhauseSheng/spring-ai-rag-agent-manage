package com.example.ragagent.manage.admin.retrieval;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.stereotype.Service;

import io.milvus.v2.client.MilvusClientV2;
import io.milvus.v2.common.IndexParam.MetricType;
import io.milvus.v2.service.vector.request.SearchReq;
import io.milvus.v2.service.vector.request.data.EmbeddedText;
import io.milvus.v2.service.vector.request.data.FloatVec;
import io.milvus.v2.service.vector.response.SearchResp;

/**
 * 混合检索（P1.1 G1）：Milvus v2 集合（dense COSINE + BM25 sparse）两路召回 + Java 侧 RRF 融合。
 *
 * <p>两路各自检索（dense 用 {@link FloatVec}，sparse 用 {@link EmbeddedText}——BM25 function
 * 由服务端对查询文本自动打分），再在 Java 内做 RRF 融合。相比 SDK hybridSearch 一次往返
 * （POC-1 实测两路合计约 8ms）多一次 RPC，但换回逐路的原始分数与源标记
 * （dense/bm25/hybrid），供召回测试展示与降级判断。</p>
 *
 * <p><b>阈值语义（与 vector 模式的行为差异，须显式声明）</b>：相似度阈值只作用于
 * <b>dense 候选</b>（检索后过滤低于 threshold 的 dense 命中）；BM25 候选不做阈值过滤，
 * 融合后的最终排序<b>不再受 threshold 限制</b>——纯 BM25 命中（专有名词/编号类查询，
 * 向量相似度低但关键词精确命中）可以进入最终结果。这正是混合检索的召回增益来源。</p>
 *
 * <p><b>融合必须加权</b>：BM25 无阈值过滤，深池（20 候选）下关键词尾部共现会压过 dense
 * 强命中——Codex 2026-12-17 三态实测 Recall@5 从 0.72 掉到 0.52。因此 RRF 采用
 * {@code w_dense×1/(k+rank_dense) + w_bm25×1/(k+rank_bm25)}，默认 w_dense=2.0、w_bm25=1.0；
 * 且 rerank 不可用（熔断）时必须回落浅池（topN），否则会退化成“无 rerank 的深池 RRF”。</p>
 */
@Service
public class HybridRetrievalService {

    private static final Logger log = LoggerFactory.getLogger(HybridRetrievalService.class);

    /** v2 集合字段名（与 MilvusV2IndexService 建表一致）。 */
    static final String DENSE_FIELD = "embedding";
    static final String SPARSE_FIELD = "sparse";
    static final String KB_FIELD = "kb_id";

    private final MilvusClientV2 client;
    private final EmbeddingModel embeddingModel;
    private final RetrievalProperties props;
    private final MilvusV2IndexService indexService;

    public HybridRetrievalService(MilvusClientV2 client, EmbeddingModel embeddingModel,
                                  RetrievalProperties props, MilvusV2IndexService indexService) {
        this.client = client;
        this.embeddingModel = embeddingModel;
        this.props = props;
        this.indexService = indexService;
    }

    /** 单条融合命中：chunkId + 融合分 + dense 原始分（可能为 null）+ 来源标记。 */
    public record HybridHit(long chunkId, double fusedScore, Double denseScore,
                            Double bm25Score, String source) {

        /** 兼容构造（S42 前形态）：无 raw BM25 分。 */
        public HybridHit(long chunkId, double fusedScore, Double denseScore, String source) {
            this(chunkId, fusedScore, denseScore, null, source);
        }
    }

    /** 单路原始命中（按分数降序）。 */
    record Candidate(long chunkId, double score) {
    }

    /**
     * 混合检索入口。异常向上抛（由调用方降级纯向量）。
     *
     * @param candidateLimit 融合后返回的最大候选数（由调用方按 rerank 开关放大：
     *                       rerank 开启时取 min(max-candidates, topN×factor)，否则 topN）
     * @param threshold      相似度阈值——只过滤 dense 候选；不影响融合后排序（见类注释）
     *
     * <p><b>两路深度必须一致</b>：dense 与 sparse 各自取 {@code limit} 个候选（同一 limit），
     * 再做 RRF 融合。若两路深度不对称（如 dense 5 / BM25 20），稀疏关键词路的优势会被放大、
     * 排序偏斜，实测 Recall@5 会从 0.72 掉到 0.52（Codex 2026-12-17 23:26 实测）。</p>
     */
    public List<HybridHit> search(Long kbId, String query, int candidateLimit, double threshold) {
        // RV-002：v2 未就绪（未重建 / 重建中 / 进程重启后启动检查失败）必须显式失败，
        // 由 RecallService 既有 catch 降级纯向量并记 WARN——否则静默返回空/半成品。
        if (!indexService.isReady()) {
            throw new IllegalStateException("v2 未就绪（collection=" + props.getCollectionName()
                    + "），请先执行 POST /api/admin/search/rebuild");
        }
        int limit = Math.max(candidateLimit, 1);
        String filter = KB_FIELD + " == \"" + kbId + "\"";

        // ① dense 路：query 经 Ollama embedding（与 v1 相同模型），COSINE 相似度（越高越近）
        List<Candidate> dense = denseSearch(query, filter, limit);
        // ② sparse 路：BM25 function 服务端打分（中文 analyzer 分词）
        List<Candidate> sparse = sparseSearch(query, filter, limit);

        // ③ 阈值只作用于 dense 候选（行为差异声明见类注释）
        dense = dense.stream().filter(c -> c.score() >= threshold).toList();

        return fuse(dense, sparse, limit, props.getRrfK(),
                props.getDenseWeight(), props.getBm25Weight(), props.isChannelTop1Seat());
    }

    private List<Candidate> denseSearch(String query, String filter, int limit) {
        float[] vector = embeddingModel.embed(query);
        SearchResp resp = client.search(SearchReq.builder()
                .collectionName(props.getCollectionName())
                .annsField(DENSE_FIELD)
                .metricType(MetricType.COSINE)
                .data(List.of(new FloatVec(vector)))
                .topK(limit)
                .filter(filter)
                .build());
        return toCandidates(resp);
    }

    private List<Candidate> sparseSearch(String query, String filter, int limit) {
        SearchResp resp = client.search(SearchReq.builder()
                .collectionName(props.getCollectionName())
                .annsField(SPARSE_FIELD)
                .metricType(MetricType.BM25)
                .data(List.of(new EmbeddedText(query)))
                .topK(limit)
                .filter(filter)
                .build());
        return toCandidates(resp);
    }

    private static List<Candidate> toCandidates(SearchResp resp) {
        List<SearchResp.SearchResult> results = resp.getSearchResults() == null
                ? List.of()
                : resp.getSearchResults().stream()
                        .flatMap(List::stream).toList();
        List<Candidate> out = new ArrayList<>(results.size());
        for (SearchResp.SearchResult r : results) {
            Object id = r.getId();
            Float score = r.getScore();
            if (id instanceof Number n && score != null) {
                out.add(new Candidate(n.longValue(), score.doubleValue()));
            }
        }
        return out;
    }

    /** 等权融合（k=60、w=1/1），保留给既有单测与等权场景。 */
    static List<HybridHit> fuse(List<Candidate> denseIn, List<Candidate> sparseIn,
                                int topN, int k) {
        return fuse(denseIn, sparseIn, topN, k, 1.0, 1.0);
    }

    /**
     * 加权 RRF 融合（纯函数，供单测直接覆盖）：
     * fused(d) = w_dense/(k + rank_dense) + w_bm25/(k + rank_bm25)，rank 从 1 起；
     * 按融合分降序取 topN。来源标记：两路都有 → "hybrid"；仅 dense → "dense"；仅 BM25 → "bm25"。
     */
    static List<HybridHit> fuse(List<Candidate> denseIn, List<Candidate> sparseIn,
                                int topN, int k, double denseWeight, double bm25Weight) {
        return fuse(denseIn, sparseIn, topN, k, denseWeight, bm25Weight, false);
    }

    /**
     * 加权 RRF + 可选「每路 top1 保席位」。
     *
     * <p><b>保席位规则</b>（P1.1-S10）：两路各自第一名无条件进入最终前 2 位（dense top1 在前、
     * BM25 top1 次之，同一 id 只占一席），其余按融合分降序补满 topN。目的：规避 RRF 的
     * 「双列表尾部共现压过单侧夺冠」位置偏差（P02：BM25 单侧命中挤掉 dense 单侧 rank5 真答案）。
     * {@code seatTop1=false} 时与旧实现逐元素一致。</p>
     */
    static List<HybridHit> fuse(List<Candidate> denseIn, List<Candidate> sparseIn,
                                int topN, int k, double denseWeight, double bm25Weight,
                                boolean seatTop1) {
        List<Candidate> dense = sortedDesc(denseIn);
        List<Candidate> sparse = sortedDesc(sparseIn);

        Map<Long, Double> fused = new LinkedHashMap<>();
        Map<Long, Double> denseScore = new LinkedHashMap<>();
        accumulate(dense, k, denseWeight, fused, denseScore);
        Map<Long, Boolean> inSparse = new LinkedHashMap<>();
        Map<Long, Double> bm25Score = new LinkedHashMap<>();
        // S42：保留 raw BM25 分（仅可观测/诊断用途；融合与排序口径不变）
        accumulate(sparse, k, bm25Weight, fused, bm25Score);
        for (Candidate c : sparse) {
            inSparse.put(c.chunkId(), true);
        }

        List<HybridHit> out = new ArrayList<>(fused.size());
        for (Map.Entry<Long, Double> e : fused.entrySet()) {
            long id = e.getKey();
            boolean hasD = denseScore.containsKey(id);
            boolean hasS = inSparse.containsKey(id);
            String source = hasD && hasS ? "hybrid" : (hasD ? "dense" : "bm25");
            out.add(new HybridHit(id, e.getValue(),
                    hasD ? denseScore.get(id) : null,
                    hasS ? bm25Score.get(id) : null, source));
        }
        out.sort(Comparator.comparingDouble(HybridHit::fusedScore).reversed());
        List<HybridHit> truncated = out.size() > topN ? new ArrayList<>(out.subList(0, topN)) : out;
        if (!seatTop1) {
            return truncated;
        }

        // 每路 top1 保席位：dense top1 在前、BM25 top1 次之（同 id 只占一席），其余按融合序补齐
        List<Long> seatIds = new ArrayList<>(2);
        if (!dense.isEmpty()) {
            seatIds.add(dense.get(0).chunkId());
        }
        if (!sparse.isEmpty() && !seatIds.contains(sparse.get(0).chunkId())) {
            seatIds.add(sparse.get(0).chunkId());
        }
        if (seatIds.isEmpty()) {
            return truncated;
        }
        Map<Long, HybridHit> byId = new LinkedHashMap<>();
        for (HybridHit h : out) {
            byId.putIfAbsent(h.chunkId(), h);
        }
        List<HybridHit> seated = new ArrayList<>(truncated.size() + seatIds.size());
        for (Long id : seatIds) {
            HybridHit hit = byId.get(id);
            if (hit != null) {
                seated.add(hit);
            }
        }
        for (HybridHit h : truncated) {
            if (!seatIds.contains(h.chunkId())) {
                seated.add(h);
            }
        }
        if (seated.size() > topN) {
            seated = new ArrayList<>(seated.subList(0, topN));
        }
        return seated;
    }

    private static void accumulate(List<Candidate> path, int k, double weight,
                                   Map<Long, Double> fused, Map<Long, Double> scoreSink) {
        for (int i = 0; i < path.size(); i++) {
            Candidate c = path.get(i);
            fused.merge(c.chunkId(), weight / (k + i + 1), Double::sum);
            if (scoreSink != null) {
                scoreSink.putIfAbsent(c.chunkId(), c.score());
            }
        }
    }

    private static List<Candidate> sortedDesc(List<Candidate> in) {
        List<Candidate> copy = new ArrayList<>(in);
        copy.sort(Comparator.comparingDouble(Candidate::score).reversed());
        return copy;
    }
}