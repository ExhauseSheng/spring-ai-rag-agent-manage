package com.example.ragagent.manage.admin.retrieval;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 检索模式与 Milvus v2 混合检索配置（P1.1 G1）。
 *
 * <p>mode 默认 {@code vector}：行为与既有纯向量链路完全一致（一键回退 = 切回 vector，
 * 老集合 {@code kb_chunks} 不动）；{@code hybrid} 时走 v2 集合（dense + BM25 sparse），
 * 失败自动降级纯向量并记日志（不允许 500）。</p>
 *
 * <p><b>hybrid 为 experimental，非默认</b>：S5 benchmark 实测 hybrid（等权 RRF、浅池、无 rerank）
 * Recall@5 = 0.72 vs vector 0.64（table 0.25→1.00），P95 96.7ms，但未达 P1 验收线 0.74；
 * 且需先执行 {@code POST /api/admin/search/rebuild} 建 v2。故默认 vector，开启前先确认 rebuild。</p>
 */
@ConfigurationProperties(prefix = "app.retrieval")
public class RetrievalProperties {

    public enum Mode {
        /** 纯向量（现状，默认）。 */
        VECTOR,
        /** dense + BM25 sparse，RRF 融合（kb_chunks_v2）。 */
        HYBRID
    }

    /** 检索模式；默认 vector，等评测基线确认后再切 hybrid。 */
    private Mode mode = Mode.VECTOR;

    /** v2 集合名（dense + sparse BM25；POC-1 实测已验证 schema）。 */
    private String collectionName = "kb_chunks_v2";

    /**
     * rebuild 运行态超时（毫秒，默认 10min）：超过该时长仍处于 RUNNING 视为僵死
     * （异步任务未启动/进程被杀/回填卡住），允许重新抢占重建权，避免 409 永久挡死。
     */
    private long rebuildTimeoutMs = 600_000L;

    /** RRF 融合常数 k（与 POC-1 一致，k=60）。 */
    private int rrfK = 60;

    /**
     * 加权 RRF 的 dense 权重。S5 sweep 实测：w=2:1 会把 table recall 从 1.00 打回 0.25
     * （总 Recall 0.64），w=0.7 更差（0.48）——权重不是好旋钮，**默认等权 1:1**；
     * 等权 + 浅池 + 无 rerank 是实测最优（0.72 / table 1.00 / P50 52ms）。
     */
    private double denseWeight = 1.0;
    /** 加权 RRF 的 BM25 权重。 */
    private double bm25Weight = 1.0;

    /** 每路候选放大倍数：limit = topN * factor（融合前两路各取 limit 个）。 */
    private int candidateFactor = 4;

    /**
     * 候选池深度（批 2：与 rerank 解耦，显式表达"深池 + 不重排"）。
     *
     * <p>{@code 0}（默认）= 保持旧行为：仅当 rerank 真正可用时放大到
     * {@code min(max-candidates, 32, topN × candidate-factor)}，否则浅池 {@code topN}。
     * {@code >0} = 无论 rerank 开/关/熔断，池深都取
     * {@code max(topN, min(candidate-depth, 32))}——用于离线实验直接表达深池不重排，
     * 不再需要用 identity stub 模拟。</p>
     */
    private int candidateDepth = 0;

    /** 中文分析器（analyzer_params type）。 */
    private String analyzer = "chinese";

    /**
     * 混合检索的最小片段数（库体检，P1.2-S45）：低于该值不允许为库选择 hybrid（含表格预设）。
     * 启发式：BM25 需要一定语料量才有统计意义，不是实测结论。
     */
    private int hybridMinChunks = 50;
    /** 混合检索片段数低于该值时给出黄色警告（允许但提示效果可能不稳定）。 */
    private int hybridWarnChunks = 200;

    /**
     * 每路 top1 保席位（P1.1-S10）：dense 与 BM25 各自第 1 名无条件进入最终前 2 位。
     * 目的：规避 RRF「双列表尾部共现压过单侧夺冠」的位置偏差（P02：BM25 单侧命中挤掉
     * dense 单侧 rank5 真答案）。关闭时与旧融合结果逐元素一致。
     */
    private boolean channelTop1Seat = true;

    /** G2 rerank 配置（本地 bge-reranker-base CPU sidecar）。 */
    private Rerank rerank = new Rerank();

    /** G3 Query 改写配置（本地 Ollama 小模型）。 */
    private QueryRewrite queryRewrite = new QueryRewrite();

    /** B1-A 查表题路由（默认关闭；评测臂显式开）。 */
    private TableRoute tableRoute = new TableRoute();

    /** B1-B 多跳分解（默认关闭）。 */
    private Multihop multihop = new Multihop();

    /** B1-B 真实 ±3 邻接上下文（默认关闭）。 */
    private Context context = new Context();

    public Multihop getMultihop() { return multihop; }
    public void setMultihop(Multihop multihop) {
        this.multihop = multihop == null ? new Multihop() : multihop;
    }
    public Context getContext() { return context; }
    public void setContext(Context context) {
        this.context = context == null ? new Context() : context;
    }

    public Mode getMode() { return mode; }
    public void setMode(Mode mode) { this.mode = mode; }
    public TableRoute getTableRoute() { return tableRoute; }
    public void setTableRoute(TableRoute tableRoute) {
        this.tableRoute = tableRoute == null ? new TableRoute() : tableRoute;
    }
    public String getCollectionName() { return collectionName; }
    public void setCollectionName(String collectionName) { this.collectionName = collectionName; }
    public long getRebuildTimeoutMs() { return rebuildTimeoutMs; }
    public void setRebuildTimeoutMs(long rebuildTimeoutMs) { this.rebuildTimeoutMs = rebuildTimeoutMs; }
    public int getRrfK() { return rrfK; }
    public void setRrfK(int rrfK) { this.rrfK = rrfK; }
    public boolean isChannelTop1Seat() { return channelTop1Seat; }
    public void setChannelTop1Seat(boolean channelTop1Seat) { this.channelTop1Seat = channelTop1Seat; }
    public double getDenseWeight() { return denseWeight; }
    public void setDenseWeight(double denseWeight) { this.denseWeight = denseWeight; }
    public double getBm25Weight() { return bm25Weight; }
    public void setBm25Weight(double bm25Weight) { this.bm25Weight = bm25Weight; }
    public int getCandidateFactor() { return candidateFactor; }
    public void setCandidateFactor(int candidateFactor) { this.candidateFactor = candidateFactor; }
    public int getCandidateDepth() { return candidateDepth; }
    public void setCandidateDepth(int candidateDepth) { this.candidateDepth = candidateDepth; }
    public String getAnalyzer() { return analyzer; }
    public void setAnalyzer(String analyzer) { this.analyzer = analyzer; }
    public int getHybridMinChunks() { return hybridMinChunks; }
    public void setHybridMinChunks(int hybridMinChunks) { this.hybridMinChunks = hybridMinChunks; }
    public int getHybridWarnChunks() { return hybridWarnChunks; }
    public void setHybridWarnChunks(int hybridWarnChunks) { this.hybridWarnChunks = hybridWarnChunks; }
    public Rerank getRerank() { return rerank; }
    public void setRerank(Rerank rerank) { this.rerank = rerank; }
    public QueryRewrite getQueryRewrite() { return queryRewrite; }
    public void setQueryRewrite(QueryRewrite queryRewrite) { this.queryRewrite = queryRewrite; }

    /**
     * B1-A 查表题路由配置（全局开关）。
     *
     * <p><b>默认 false</b>：新路径先灰度，评测臂用 {@code --app.retrieval.table-route.enabled=true}
     * 显式打开；库级三态（V17 + QaConfig 字段）等本批验收通过后再加（组长复审 §7 第 3 条）。</p>
     *
     * <p>开启后只对命中规则的题改变检索路径：{@code mode→HYBRID}，并<b>同时关闭该题的
     * rerank 与 query 改写</b>——表题要的是 BM25 精确行，hybrid+rerank 历史实测净伤，
     * 改写对「第N题答案」这类精确查询无益。hybrid 异常/空/全 stale 一律回退纯向量。</p>
     */
    public static class TableRoute {

        /** 全局开关；默认关（关=与改造前逐字节等价的行为）。 */
        private boolean enabled = false;

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
    }

    /**
     * rerank 参数（POC-2 选型：bge-reranker-base CPU，top20 P95 718.6ms）。
     *
     * <p><b>experimental，默认关闭</b>：S5 sweep 实测 160 字截断下 Recall@5 0.52（负收益），
     * 原因是 160 字把答案 span 切出送检文本（D05 同一 chunk：-0.227 vs 512 字 +2.176；
     * 25 道答案题中 18 题 span 在 160 字外）。现默认 512 字 + 句边界截断、timeout 2000ms、
     * 预算 4000；质量/延迟仍待复跑确认。代码与 sidecar 保留，开启需另起 8010 sidecar。
     * sidecar 不可用/超时 → 原序降级（绝不 500），连续失败熔断。</p>
     */
    public static class Rerank {

        /**
         * 硬上限截断后，未重排尾部的排序策略（批 2）。
         *
         * <p>{@link #APPEND}（默认，= 主干老行为）：未重排尾部按原检索序追加在重排前缀之后。
         * {@link #NORMALIZED}（opt-in）：前缀 rerank 分在本次前缀内 min-max 归一到 [0,1]，
         * 尾部用检索分（同 [0,1] 量纲）一起统一排序，被截断的候选可凭检索分翻上来。</p>
         *
         * <p><b>为什么默认 APPEND</b>：min-max 归一必然在 k 条前缀里产生一个 0.0
         * （每次都会有一条已重排候选掉到所有未重排候选之后），这是结构性行为变更，
         * 属于待 eval 决策的调参项；本批不做 eval ⇒ 先 opt-in，默认行为零变化。</p>
         */
        public enum TailStrategy {
            APPEND,
            NORMALIZED
        }

        private boolean enabled = false;
        private String endpoint = "http://127.0.0.1:8010";
        /** 端到端超时；S10 由 900→2000：S5 实测 M01 单题 1017ms 会被 900ms 误判降级。 */
        private int timeoutMs = 2000;
        /** 送 rerank 的最大候选数（≤32）。 */
        private int maxCandidates = 32;
        /** 连续失败达到该次数后熔断。 */
        private int circuitFailureThreshold = 3;
        /** 熔断打开时长（毫秒），期内直接跳过 rerank。 */
        private long circuitOpenMs = 60_000L;
        /**
         * 送 rerank 的总字符预算（S10: 1600→4000）。
         *
         * <p><b>P1.2-S37 起不再用于截断候选</b>：旧实现按该预算逐段累加，超出部分被“冻结”在
         * rerank 前缀之后、永远升不上去（budget 越小越吃亏）。现在 rerank 开启时对池内
         * <b>全部候选</b>打分，成本改由池深（candidate-factor/max-candidates）控制。
         * 该配置保留以兼容旧配置文件，不再影响排序。</p>
         */
        @Deprecated
        private int charBudget = 4000;

        /**
         * 硬上限保护（S37）：一次 rerank 最多打分多少条候选。默认 32 = 现有 max-candidates。
         * 池深超过该值时，超出部分保持 dense/融合序追加在 rerank 前缀之后，并计数
         * {@code tailTruncated}（日志 + 评测 json 均输出；验收要求为 0）。
         */
        private int maxRerankCandidates = 32;

        /** 截断尾部策略（批 2）：append=老行为（默认）；normalized=同尺度归一后可翻上来。 */
        private TailStrategy tailStrategy = TailStrategy.APPEND;
        /**
         * 单段送检截断长度（按句边界，字符）。S10: 160→512——实测 160 字会把答案 span 切出送检文本
         * （D05 同一 chunk：160 字 rerankScore=-0.227 vs 512 字 +2.176；25 道答案题中 18 题 span 落在 160 字外）。
         */
        private int maxDocChars = 512;

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
        public String getEndpoint() { return endpoint; }
        public void setEndpoint(String endpoint) { this.endpoint = endpoint; }
        public int getTimeoutMs() { return timeoutMs; }
        public void setTimeoutMs(int timeoutMs) { this.timeoutMs = timeoutMs; }
        public int getMaxCandidates() { return maxCandidates; }
        public void setMaxCandidates(int maxCandidates) { this.maxCandidates = maxCandidates; }
        public int getCircuitFailureThreshold() { return circuitFailureThreshold; }
        public void setCircuitFailureThreshold(int circuitFailureThreshold) {
            this.circuitFailureThreshold = circuitFailureThreshold;
        }
        public long getCircuitOpenMs() { return circuitOpenMs; }
        public void setCircuitOpenMs(long circuitOpenMs) { this.circuitOpenMs = circuitOpenMs; }
        public int getCharBudget() { return charBudget; }
        public void setCharBudget(int charBudget) { this.charBudget = charBudget; }
        public int getMaxRerankCandidates() { return maxRerankCandidates; }
        public void setMaxRerankCandidates(int maxRerankCandidates) {
            this.maxRerankCandidates = maxRerankCandidates;
        }
        public TailStrategy getTailStrategy() { return tailStrategy; }
        public void setTailStrategy(TailStrategy tailStrategy) {
            this.tailStrategy = tailStrategy == null ? TailStrategy.APPEND : tailStrategy;
        }
        public int getMaxDocChars() { return maxDocChars; }
        public void setMaxDocChars(int maxDocChars) { this.maxDocChars = maxDocChars; }
    }

    /**
     * G3 Query 改写：本地 Ollama 小模型把口语化问题改写成一条检索 query。
     * 失败/超时/空返回 → 原 query（绝不 500）；规则短路与缓存省延迟；enabled=false 时不发任何 HTTP。
     *
     * <p><b>experimental，默认关闭</b>：S5 四臂实测中 G1 hybrid / G2 rerank 均未胜过 P0 向量基线，
     * G3 不在默认链路叠加不确定性；仅显式开启时生效，关闭即完全等价现状。</p>
     */
    public static class QueryRewrite {
        private boolean enabled = false;
        private String endpoint = "http://localhost:11434";
        /** 小模型（不加载 qwen3:8b：6GB 显存装不下，且会挤掉 embedding）。 */
        private String model = "qwen2.5:1.5b";
        /** 改写超时；实测 P95 超过 300ms 时按实测值上调（超时即回退原 query）。 */
        private int timeoutMs = 300;
        /** 1 = 只改写不多发；>1 时多路检索后 RRF 合并（默认不启用）。 */
        private int maxVariants = 1;
        /** 输出 token 上限。 */
        private int numPredict = 64;
        /** 模型驻留时间（秒级字符串，Ollama keep_alive）。 */
        private String keepAlive = "5m";
        /** 进程内缓存条数上限（LRU）。 */
        private int cacheSize = 1000;
        /** 缓存 TTL（毫秒）。 */
        private long cacheTtlMs = 30 * 60 * 1000L;

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
        public String getEndpoint() { return endpoint; }
        public void setEndpoint(String endpoint) { this.endpoint = endpoint; }
        public String getModel() { return model; }
        public void setModel(String model) { this.model = model; }
        public int getTimeoutMs() { return timeoutMs; }
        public void setTimeoutMs(int timeoutMs) { this.timeoutMs = timeoutMs; }
        public int getMaxVariants() { return maxVariants; }
        public void setMaxVariants(int maxVariants) { this.maxVariants = maxVariants; }
        public int getNumPredict() { return numPredict; }
        public void setNumPredict(int numPredict) { this.numPredict = numPredict; }
        public String getKeepAlive() { return keepAlive; }
        public void setKeepAlive(String keepAlive) { this.keepAlive = keepAlive; }
        public int getCacheSize() { return cacheSize; }
        public void setCacheSize(int cacheSize) { this.cacheSize = cacheSize; }
        public long getCacheTtlMs() { return cacheTtlMs; }
        public void setCacheTtlMs(long cacheTtlMs) { this.cacheTtlMs = cacheTtlMs; }
    }

    /**
     * B1-B 多跳分解（全局开关，默认关；无 KB 级三态、无 V17）。
     *
     * <p>开启后只对**规则确定的多跳**问题生效（分号并列 / 多问号 / 并列项+公共后缀）；
     * 子路各自检索、不 rerank、不改写；任一路异常或部分为空 → 回退原 query；
     * 全部为空 → 空结果拒答。单跳/改写题零影响。</p>
     */
    public static class Multihop {

        private boolean enabled = false;
        /** 最多几路子问题（2–3；>3 不拆）。 */
        private int maxSubQueries = 3;
        /** 子路各自的 topK（3–5）。 */
        private int subTopK = 5;
        // 英文并列（and/vs/versus/respectively）拆分为**未支持**（§1.1 R4 只在设计里出现，
        // 本批无实现）；不保留空开关：要做需单独提需求 + 用例。
        /**
         * 合并时给「原 query 路径」保留的席位数（1–3）：B 双向实验用 2（变体 A）/ 3（变体 B）。
         * 原路径参与合并是「合并不得伤害原路径」的确定性保证（LOSE=0/REGRESS=0 硬条件）。
         */
        private int origSeats = 2;
        /**
         * 子路检索模式实验臂：{@code inherit}（默认，跟随库策略）/ {@code vector} / {@code hybrid}。
         * 子路始终不 rerank、不改写。
         */
        private SubMode subMode = SubMode.INHERIT;

        /** 子路模式（实验臂，默认跟随库配置）。 */
        public enum SubMode {
            INHERIT,
            VECTOR,
            HYBRID
        }

        /** 席位选择策略：{@code RANK}=按原 rank 取前 k（默认）；{@code DIVERSE}=先按文档去重各 1 条。 */
        public enum SeatStrategy {
            RANK,
            DIVERSE
        }

        private SeatStrategy seatStrategy = SeatStrategy.RANK;

        public SeatStrategy getSeatStrategy() { return seatStrategy; }
        public void setSeatStrategy(SeatStrategy seatStrategy) {
            this.seatStrategy = seatStrategy == null ? SeatStrategy.RANK : seatStrategy;
        }

        public int getOrigSeats() { return origSeats; }
        public void setOrigSeats(int origSeats) { this.origSeats = origSeats; }
        public SubMode getSubMode() { return subMode; }
        public void setSubMode(SubMode subMode) { this.subMode = subMode == null ? SubMode.INHERIT : subMode; }

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
        public int getMaxSubQueries() { return maxSubQueries; }
        public void setMaxSubQueries(int maxSubQueries) { this.maxSubQueries = maxSubQueries; }
        public int getSubTopK() { return subTopK; }
        public void setSubTopK(int subTopK) { this.subTopK = subTopK; }
    }

    /**
     * B1-B 真实 ±3 邻接上下文（全局开关，默认关；评测臂显式开）。
     *
     * <p>预算 12000 总 / 2400 每命中（radius 3）：诊断复算显示该预算才能保住 A 的
     * loose 65/79=0.8228；8000/1600 是成本降档（loose≈59/79）。改预算必须重生成 v4 基线。</p>
     */
    public static class Context {

        private boolean enabled = false;
        /** 邻接半径：只取同文档 seq±radius。 */
        private int radius = 3;
        /** 每次问答的上下文总字符上限。 */
        private int maxTotalChars = 12_000;
        /** 每个 final hit 的上下文上限。 */
        private int maxPerHitChars = 2_400;

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
        public int getRadius() { return radius; }
        public void setRadius(int radius) { this.radius = radius; }
        public int getMaxTotalChars() { return maxTotalChars; }
        public void setMaxTotalChars(int maxTotalChars) { this.maxTotalChars = maxTotalChars; }
        public int getMaxPerHitChars() { return maxPerHitChars; }
        public void setMaxPerHitChars(int maxPerHitChars) { this.maxPerHitChars = maxPerHitChars; }
    }
}