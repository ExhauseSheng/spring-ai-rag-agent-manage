package com.example.ragagent.manage.admin.eval;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.example.ragagent.manage.admin.common.BizException;
import com.example.ragagent.manage.admin.eval.dto.EvalDatasetImportRequest;
import com.example.ragagent.manage.admin.eval.dto.EvalDatasetView;
import com.example.ragagent.manage.admin.eval.dto.EvalRunPage;
import com.example.ragagent.manage.admin.eval.dto.EvalRunRequest;
import com.example.ragagent.manage.admin.eval.dto.EvalRunView;
import com.example.ragagent.manage.admin.eval.entity.EvalCase;
import com.example.ragagent.manage.admin.eval.entity.EvalDataset;
import com.example.ragagent.manage.admin.eval.entity.EvalRun;
import com.example.ragagent.manage.admin.eval.entity.EvalRunCase;
import com.example.ragagent.manage.admin.recall.RecallService;
import com.example.ragagent.manage.admin.recall.dto.RecallResult;
import com.example.ragagent.manage.admin.retrieval.RetrievalProperties;

import tools.jackson.databind.ObjectMapper;

/**
 * 检索评测（G4）：数据集导入 + 异步 runner + 指标汇总。
 *
 * <p><b>口径（必须与 tools/eval/run_baseline.py 一致）</b>：
 * 每题只传 question 调 {@link RecallService}（topN/threshold 取库自身配置，与脚本一致）；
 * expected span 命中 top-5 content 即通过（match_mode=all 要求全部）；no_answer 题不计入
 * Recall 分母，仅统计"零命中=正确拒答"；MRR/nDCG 只在非 no_answer 题上平均；p50/p95 线性插值。</p>
 *
 * <p><b>互斥</b>：单实例同一时刻只允许一个 RUNNING（内存标志 + DB 状态双检），并发启动返回 409。
 * <b>零 LLM 成本</b>：runner 只调用检索，不调用对话模型。</p>
 */
@Service
public class EvalService {

    private static final Logger log = LoggerFactory.getLogger(EvalService.class);
    private static final String STATUS_RUNNING = "RUNNING";
    private static final String STATUS_DONE = "DONE";
    private static final String STATUS_FAILED = "FAILED";

    private final EvalDatasetMapper datasetMapper;
    private final EvalCaseMapper caseMapper;
    private final EvalRunMapper runMapper;
    private final EvalRunCaseMapper runCaseMapper;
    private final RecallService recallService;
    private final RetrievalProperties retrievalProperties;
    private final ObjectMapper objectMapper;

    /** 单实例 runner 互斥。 */
    private final AtomicBoolean running = new AtomicBoolean(false);

    /** 僵死判定：RUNNING 超过该时长视为僵死（进程重启/线程异常退出），允许复位后重新启动。 */
    private final AtomicLong runningSinceMs = new AtomicLong(0L);

    /** 评测 run 僵死超时（默认 30 分钟，可用 app.eval.run-timeout-ms 覆盖）。 */
    @org.springframework.beans.factory.annotation.Value("${app.eval.run-timeout-ms:1800000}")
    private long runTimeoutMs = 1_800_000L;

    public EvalService(EvalDatasetMapper datasetMapper, EvalCaseMapper caseMapper,
                       EvalRunMapper runMapper, EvalRunCaseMapper runCaseMapper,
                       RecallService recallService, RetrievalProperties retrievalProperties,
                       ObjectMapper objectMapper) {
        this.datasetMapper = datasetMapper;
        this.caseMapper = caseMapper;
        this.runMapper = runMapper;
        this.runCaseMapper = runCaseMapper;
        this.recallService = recallService;
        this.retrievalProperties = retrievalProperties;
        this.objectMapper = objectMapper;
    }

    // ===== 数据集导入 =====

    /**
     * 导入 golden-set 形状的数据集（幂等：同 name+version 已存在 → 409）。
     *
     * <p>示例（可直接 curl）：
     * <pre>
     * curl -X POST http://localhost:8091/api/admin/eval/datasets/import \
     *   -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
     *   --data-binary @docs/eval/golden-set-v1.json
     * </pre>
     * （golden 文件顶层含 dataset/version/questions，字段名与本接口兼容：dataset→name）
     */
    @Transactional
    public Map<String, Object> importDataset(EvalDatasetImportRequest request) {
        if (request == null || request.name() == null || request.name().isBlank()) {
            throw new BizException(400, "name 不能为空");
        }
        if (request.version() == null || request.version().isBlank()) {
            throw new BizException(400, "version 不能为空");
        }
        if (request.questions() == null || request.questions().isEmpty()) {
            throw new BizException(400, "questions 不能为空");
        }
        Long exists = datasetMapper.selectCount(new LambdaQueryWrapper<EvalDataset>()
                .eq(EvalDataset::getName, request.name().trim())
                .eq(EvalDataset::getVersion, request.version().trim()));
        if (exists != null && exists > 0) {
            throw new BizException(409, "数据集已存在（name+version）");
        }

        EvalDataset dataset = new EvalDataset();
        dataset.setName(request.name().trim());
        dataset.setVersion(request.version().trim());
        dataset.setDescription(request.description());
        datasetMapper.insert(dataset);

        for (Map<String, Object> q : request.questions()) {
            EvalCase row = new EvalCase();
            row.setDatasetId(dataset.getId());
            row.setQid(String.valueOf(q.getOrDefault("id", "")));
            row.setDifficulty(String.valueOf(q.getOrDefault("difficulty", "direct")));
            row.setQuestion(String.valueOf(q.getOrDefault("question", "")));
            row.setNotes(q.get("note") == null ? null : String.valueOf(q.get("note")));
            row.setExpectedJson(toJson(expectedOf(q)));
            caseMapper.insert(row);
        }
        return Map.of("datasetId", String.valueOf(dataset.getId()),
                "cases", request.questions().size());
    }

    /**
     * 只保留 scoring 所需字段（与离线脚本 expected_spans 规则一致）。
     *
     * <p>重要：no_answer 题即使带 {@code answer_span: ""} 也必须视为<b>无 span</b>
     * （脚本 expected_spans() 对 difficulty=no_answer 直接返回 []）；否则空串作为 span
     * 会让 {@code content.contains("")} 恒真，把拒答题误判为命中。</p>
     *
     * <p><b>v1.1 schema 形状归一（P1.1-S19 P1-A）</b>：golden-set 的 M01/M02 用
     * {@code expected_spans: [{chunk_id, span}]}。直接 {@code String.valueOf(map)} 会得到
     * "{chunk_id=…, span=…}" 这种语料里 0 次出现的串 → 永远判不中，且与离线脚本
     * {@code expected_spans()} 结构性分歧。这里统一取 {@code span} 值，trim 后丢弃空白，
     * 与 {@link EvalMetrics#scoreCase} 的 {@code filter(!isBlank)} 及 Python 脚本完全对齐。</p>
     */
    private static Map<String, Object> expectedOf(Map<String, Object> q) {
        Map<String, Object> expected = new LinkedHashMap<>();
        expected.put("kb_id", String.valueOf(q.get("kb_id")));
        boolean noAnswer = "no_answer".equals(String.valueOf(q.get("difficulty")));
        Object spans = q.get("expected_spans");
        if (noAnswer) {
            expected.put("expected_spans", List.of());
        } else if (spans instanceof List<?> list && !list.isEmpty()) {
            expected.put("expected_spans", list.stream().map(EvalService::spanOf)
                    .filter(java.util.Objects::nonNull).toList());
        } else {
            String answer = q.get("answer_span") == null ? ""
                    : String.valueOf(q.get("answer_span")).trim();
            expected.put("expected_spans", answer.isBlank() ? List.of() : List.of(answer));
        }
        expected.put("match_mode", q.get("match_mode") == null ? "any" : String.valueOf(q.get("match_mode")));
        if (q.get("expected_chunk_ids") != null) {
            expected.put("expected_chunk_ids", q.get("expected_chunk_ids"));
        }
        if (q.get("expected_doc_ids") != null) {
            expected.put("expected_doc_ids", q.get("expected_doc_ids"));
        }
        return expected;
    }

    /**
     * expected_spans 元素归一：dict（v1.1）取 {@code span}，其他形状走 String.valueOf；
     * trim 后空白返回 null（由调用方丢弃）。
     */
    private static String spanOf(Object element) {
        Object value = element;
        if (element instanceof Map<?, ?> map) {
            value = map.get("span");
        }
        if (value == null) {
            return null;
        }
        String text = String.valueOf(value).trim();
        return text.isEmpty() ? null : text;
    }

    /** 数据集列表（P1.1-S17 D）：按创建时间倒序，caseCount 为 int；仅 ADMIN 接口调用。 */
    public List<EvalDatasetView> listDatasets() {
        List<EvalDataset> datasets = datasetMapper.selectList(new LambdaQueryWrapper<EvalDataset>()
                .orderByDesc(EvalDataset::getCreatedAt).orderByDesc(EvalDataset::getId));
        List<EvalDatasetView> out = new ArrayList<>(datasets.size());
        for (EvalDataset dataset : datasets) {
            Long count = caseMapper.selectCount(new LambdaQueryWrapper<EvalCase>()
                    .eq(EvalCase::getDatasetId, dataset.getId()));
            out.add(new EvalDatasetView(
                    dataset.getId(), dataset.getName(), dataset.getVersion(), dataset.getDescription(),
                    count == null ? 0 : (int) Math.min(count, Integer.MAX_VALUE), dataset.getCreatedAt()));
        }
        return out;
    }

    // ===== 启动/执行 =====

    public Map<String, Object> startRun(EvalRunRequest request) {
        if (request == null || request.datasetId() == null) {
            throw new BizException(400, "datasetId 不能为空");
        }
        EvalDataset dataset = datasetMapper.selectById(request.datasetId());
        if (dataset == null) {
            throw new BizException(404, "数据集不存在");
        }
        // 先校验 config，非法配置在同步段就 400，绝不进后台线程（否则线程抛未捕获异常 → 永久 RUNNING）
        Map<String, Object> config = request.config() == null ? Map.of() : request.config();
        validateConfig(config);
        // 僵死复位：DB 里 RUNNING 超过 runTimeoutMs 的行置 FAILED；进程内标志同理
        resetStaleRuns();
        resetStaleInMemoryFlag();
        Long runningDb = runMapper.selectCount(new LambdaQueryWrapper<EvalRun>()
                .eq(EvalRun::getDatasetId, request.datasetId())
                .eq(EvalRun::getStatus, STATUS_RUNNING));
        if ((runningDb != null && runningDb > 0) || !running.compareAndSet(false, true)) {
            throw new BizException(409, "已有评测正在运行");
        }
        runningSinceMs.set(System.currentTimeMillis());

        Long uid = currentUid();
        EvalRun run = new EvalRun();
        run.setDatasetId(request.datasetId());
        run.setLabel(request.label());
        run.setConfigJson(toJson(request.config() == null ? Map.of() : request.config()));
        run.setStatus(STATUS_RUNNING);
        run.setStartedAt(LocalDateTime.now());
        run.setCreatedBy(uid);
        try {
            runMapper.insert(run);
        } catch (RuntimeException e) {
            running.set(false);
            throw e;
        }
        // 自调用不走代理：用显式线程池语义的独立线程（parseExecutor 由 Spring 管理，这里用轻量线程避免@Async失效）
        Thread worker = new Thread(() -> {
            try {
                execute(run, uid, config);
            } catch (Throwable t) {
                // 兜底：Error 级异常也要释放互斥标志，否则之后所有 /runs 恒 409
                log.error("评测线程异常退出 runId={}", run.getId(), t);
                running.set(false);
            }
        }, "eval-runner");
        worker.setDaemon(true);
        worker.start();
        return Map.of("runId", String.valueOf(run.getId()), "status", STATUS_RUNNING);
    }

    private void execute(EvalRun run, Long uid, Map<String, Object> config) {
        // restore 必须在 try 之外声明：配置覆盖若在中途抛异常，finally 仍要能还原（否则真实问答链路被污染）
        Map<String, Object> restore = new LinkedHashMap<>();
        try {
            applyConfigOverride(config, restore);
            // runner 需要越权读取被评测库（ADMIN 身份，与触发者一致）
            SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                    uid, "eval", List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));

            List<EvalCase> cases = caseMapper.selectList(new LambdaQueryWrapper<EvalCase>()
                    .eq(EvalCase::getDatasetId, run.getDatasetId())
                    .orderByAsc(EvalCase::getQid));
            List<EvalMetrics.Row> rows = new ArrayList<>(cases.size());
            for (EvalCase evalCase : cases) {
                Map<String, Object> expected = fromJson(evalCase.getExpectedJson());
                Long kbId = parseLong(expected.get("kb_id"));
                @SuppressWarnings("unchecked")
                List<String> spans = (List<String>) expected.getOrDefault("expected_spans", List.of());
                String matchMode = String.valueOf(expected.getOrDefault("match_mode", "any"));

                List<RecallResult.Hit> hits = List.of();
                long t0 = System.currentTimeMillis();
                boolean error = false;
                try {
                    // 与离线脚本一致：只传 question，topN/threshold 用库自身配置
                    hits = recallService.recall(kbId, evalCase.getQuestion(), null, null).hits();
                } catch (Exception e) {
                    error = true;
                    log.warn("评测题检索失败 qid={} reason={}", evalCase.getQid(), e.getMessage());
                }
                int latencyMs = (int) Math.max(0, System.currentTimeMillis() - t0);

                List<EvalMetrics.ScoredHit> scoredHits = hits.stream()
                        .map(h -> new EvalMetrics.ScoredHit(h.content())).toList();
                EvalMetrics.CaseScore score = EvalMetrics.scoreCase(spans, matchMode, scoredHits);
                boolean refused = "no_answer".equals(evalCase.getDifficulty()) && hits.isEmpty();

                rows.add(new EvalMetrics.Row(evalCase.getDifficulty(), score.passed(), refused,
                        score.firstHitRank(), score.ndcg5(), latencyMs));

                EvalRunCase rc = new EvalRunCase();
                rc.setRunId(run.getId());
                rc.setCaseId(evalCase.getId());
                rc.setPassed(score.passed() ? 1 : 0);
                rc.setRank(score.firstHitRank());
                rc.setHitsJson(toJson(compactHits(hits)));
                rc.setLatencyMs(latencyMs);
                runCaseMapper.insert(rc);
                if (error) {
                    log.warn("评测题 {} 无结果（计为未命中）", evalCase.getQid());
                }
            }

            run.setStatus(STATUS_DONE);
            run.setMetricsJson(toJson(EvalMetrics.summarize(rows)));
            run.setFinishedAt(LocalDateTime.now());
            runMapper.updateById(run);
            log.info("评测完成 runId={} questionCount={} metrics={}",
                    run.getId(), rows.size(), run.getMetricsJson());
        } catch (Exception e) {
            log.error("评测执行失败 runId={}", run.getId(), e);
            run.setStatus(STATUS_FAILED);
            run.setFinishedAt(LocalDateTime.now());
            try {
                runMapper.updateById(run);
            } catch (Exception ignored) {
                // 状态更新失败仅留内存日志
            }
        } finally {
            SecurityContextHolder.clearContext();
            restoreConfig(restore);
            runningSinceMs.set(0L);
            running.set(false);
        }
    }

    /**
     * 应用 config 覆盖（同步于 runner 生命周期；单实例互斥下无并发）。
     * 支持 mode=vector|hybrid、dense_weight、bm25_weight、rerank_enabled。
     *
     * <p><b>调用顺序保证</b>：先把原值写入 {@code restore}，再逐字段"先解析后赋值"，
     * 因此即使中途异常，{@code restore} 也已填好、{@code finally} 里 {@code restoreConfig} 能完整还原。
     * 非法值在 {@link #validateConfig} 阶段已被 400 拦掉，这里再兜一层（跳过并不赋值 + WARN）。</p>
     *
     * <p><b>注意</b>：这是**全局单例配置**的临时覆盖——runner 跑 30 题期间，所有在线真实检索请求
     * 都会受该覆盖影响（已知限制，故此处打 WARN）。</p>
     */
    private void applyConfigOverride(Map<String, Object> config, Map<String, Object> restore) {
        if (config == null || config.isEmpty()) {
            return;
        }
        restore.put("mode", retrievalProperties.getMode());
        restore.put("dense", retrievalProperties.getDenseWeight());
        restore.put("bm25", retrievalProperties.getBm25Weight());
        restore.put("rerank", retrievalProperties.getRerank().isEnabled());
        log.warn("评测运行期间将临时覆盖全局检索配置（其余在线请求会受影响）runConfig={} 原值={}", config, restore);
        if (config.get("mode") != null) {
            try {
                retrievalProperties.setMode(RetrievalProperties.Mode.valueOf(
                        String.valueOf(config.get("mode")).trim().toUpperCase(Locale.ROOT)));
            } catch (RuntimeException e) {
                log.warn("忽略非法 mode={}（沿用 {}）", config.get("mode"), retrievalProperties.getMode());
            }
        }
        if (config.get("dense_weight") != null) {
            Double v = tryDouble(config.get("dense_weight"));
            if (v != null) {
                retrievalProperties.setDenseWeight(v);
            }
        }
        if (config.get("bm25_weight") != null) {
            Double v = tryDouble(config.get("bm25_weight"));
            if (v != null) {
                retrievalProperties.setBm25Weight(v);
            }
        }
        if (config.get("rerank_enabled") != null) {
            retrievalProperties.getRerank().setEnabled(
                    Boolean.parseBoolean(String.valueOf(config.get("rerank_enabled")).trim()));
        }
    }

    /** 同步段校验 config（非法即 400，保证后台线程不会因解析失败抛未捕获异常）。 */
    private static void validateConfig(Map<String, Object> config) {
        if (config == null || config.isEmpty()) {
            return;
        }
        Object mode = config.get("mode");
        if (mode != null) {
            String v = String.valueOf(mode).trim().toUpperCase(Locale.ROOT);
            if (!"VECTOR".equals(v) && !"HYBRID".equals(v)) {
                throw new BizException(400, "config.mode 只能是 vector 或 hybrid");
            }
        }
        requireNumber(config.get("dense_weight"), "config.dense_weight");
        requireNumber(config.get("bm25_weight"), "config.bm25_weight");
        Object rerank = config.get("rerank_enabled");
        if (rerank != null) {
            String v = String.valueOf(rerank).trim().toLowerCase(Locale.ROOT);
            if (!"true".equals(v) && !"false".equals(v)) {
                throw new BizException(400, "config.rerank_enabled 只能是 true/false");
            }
        }
    }

    private static void requireNumber(Object raw, String name) {
        if (raw == null) {
            return;
        }
        Double v = tryDouble(raw);
        if (v == null) {
            throw new BizException(400, name + " 必须是数字");
        }
        if (v <= 0 || v > 10) {
            throw new BizException(400, name + " 必须在 (0, 10] 之间");
        }
    }

    private static Double tryDouble(Object raw) {
        try {
            return Double.valueOf(String.valueOf(raw).trim());
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** DB 侧僵死复位：RUNNING 且 started_at 超过 runTimeoutMs 的 run 置 FAILED（否则该 dataset 永久 409）。 */
    private void resetStaleRuns() {
        try {
            LocalDateTime cutoff = LocalDateTime.now().minus(java.time.Duration.ofMillis(runTimeoutMs));
            List<EvalRun> stale = runMapper.selectList(new LambdaQueryWrapper<EvalRun>()
                    .eq(EvalRun::getStatus, STATUS_RUNNING)
                    .lt(EvalRun::getStartedAt, cutoff));
            for (EvalRun r : stale) {
                r.setStatus(STATUS_FAILED);
                r.setFinishedAt(LocalDateTime.now());
                runMapper.updateById(r);
                log.warn("评测 run 疑似僵死（RUNNING 超过 {} ms），已置 FAILED runId={}", runTimeoutMs, r.getId());
            }
        } catch (Exception e) {
            log.warn("僵死 run 复位失败（忽略，不阻断启动）reason={}", e.getMessage());
        }
    }

    /** 进程内标志僵死复位：worker 线程异常退出会让 running 永远 true，之后所有 /runs 恒 409。 */
    private void resetStaleInMemoryFlag() {
        if (!running.get()) {
            return;
        }
        long since = runningSinceMs.get();
        if (since > 0 && System.currentTimeMillis() - since <= runTimeoutMs) {
            return;
        }
        if (running.compareAndSet(true, false)) {
            log.warn("进程内评测标志疑似僵死（超过 {} ms），已复位以允许重新启动", runTimeoutMs);
        }
    }

    private void restoreConfig(Map<String, Object> restore) {
        if (restore == null || restore.isEmpty()) {
            return;
        }
        if (restore.get("mode") instanceof RetrievalProperties.Mode mode) {
            retrievalProperties.setMode(mode);
        }
        if (restore.get("dense") instanceof Double dense) {
            retrievalProperties.setDenseWeight(dense);
        }
        if (restore.get("bm25") instanceof Double bm25) {
            retrievalProperties.setBm25Weight(bm25);
        }
        if (restore.get("rerank") instanceof Boolean rerank) {
            retrievalProperties.getRerank().setEnabled(rerank);
        }
    }

    // ===== 查询 =====

    public EvalRunPage pageRuns(int page, int size, Long datasetId) {
        int current = Math.max(page, 1);
        int pageSize = Math.min(Math.max(size, 1), 100);
        LambdaQueryWrapper<EvalRun> qw = new LambdaQueryWrapper<>();
        if (datasetId != null) {
            qw.eq(EvalRun::getDatasetId, datasetId);
        }
        qw.orderByDesc(EvalRun::getStartedAt).orderByDesc(EvalRun::getId);
        Page<EvalRun> mpPage = new Page<>(current, pageSize);
        runMapper.selectPage(mpPage, qw);
        int total = (int) Math.min(mpPage.getTotal(), Integer.MAX_VALUE);
        return new EvalRunPage(total, pageSize, current,
                mpPage.getRecords().stream().map(r -> view(r, List.of())).toList());
    }

    public EvalRunView runDetail(Long id) {
        EvalRun run = runMapper.selectById(id);
        if (run == null) {
            throw new BizException(404, "评测运行不存在");
        }
        List<EvalRunCase> runCases = runCaseMapper.selectList(new LambdaQueryWrapper<EvalRunCase>()
                .eq(EvalRunCase::getRunId, id).orderByAsc(EvalRunCase::getId));
        List<Long> caseIds = runCases.stream().map(EvalRunCase::getCaseId).toList();
        Map<Long, EvalCase> casesById = new LinkedHashMap<>();
        if (!caseIds.isEmpty()) {
            for (EvalCase c : caseMapper.selectBatchIds(caseIds)) {
                casesById.put(c.getId(), c);
            }
        }
        List<EvalRunView.CaseView> caseViews = new ArrayList<>();
        for (EvalRunCase rc : runCases) {
            EvalCase c = casesById.get(rc.getCaseId());
            caseViews.add(new EvalRunView.CaseView(rc.getCaseId(),
                    c == null ? null : c.getQid(), c == null ? null : c.getDifficulty(),
                    c == null ? null : c.getQuestion(),
                    rc.getPassed() != null && rc.getPassed() == 1,
                    rc.getRank() == null ? 0 : rc.getRank(),
                    rc.getLatencyMs() == null ? 0 : rc.getLatencyMs(),
                    readList(rc.getHitsJson())));
        }
        return view(run, caseViews);
    }

    /**
     * 重算历史 run 的 metrics（P1.1-S19 P1-B）：用已落盘的 {@code eval_run_case.hits_json}
     * + {@code eval_case.expected_json} 重建逐题 Row，再调 {@link EvalMetrics#summarize}，
     * 把新 metrics_json 写回。**不重新召回、零 LLM/token 成本**。
     *
     * <p>只允许 DONE 的 run（RUNNING 没有完整逐题结果，重算会得到错误指标 → 409）。
     * 返回 before/after nDCG 便于审计。</p>
     */
    public Map<String, Object> recomputeRunMetrics(Long runId) {
        EvalRun run = runMapper.selectById(runId);
        if (run == null) {
            throw new BizException(404, "评测运行不存在");
        }
        if (!STATUS_DONE.equals(run.getStatus())) {
            throw new BizException(409, "仅 DONE 的评测可重算指标");
        }
        List<EvalRunCase> runCases = runCaseMapper.selectList(new LambdaQueryWrapper<EvalRunCase>()
                .eq(EvalRunCase::getRunId, runId));
        Map<Long, EvalCase> casesById = new LinkedHashMap<>();
        List<Long> caseIds = runCases.stream().map(EvalRunCase::getCaseId).toList();
        if (!caseIds.isEmpty()) {
            for (EvalCase c : caseMapper.selectBatchIds(caseIds)) {
                casesById.put(c.getId(), c);
            }
        }
        List<EvalMetrics.Row> rows = new ArrayList<>(runCases.size());
        for (EvalRunCase rc : runCases) {
            EvalCase c = casesById.get(rc.getCaseId());
            if (c == null) {
                continue;
            }
            Map<String, Object> expected = fromJson(c.getExpectedJson());
            @SuppressWarnings("unchecked")
            List<String> spans = (List<String>) expected.getOrDefault("expected_spans", List.of());
            String matchMode = String.valueOf(expected.getOrDefault("match_mode", "any"));
            List<Map<String, Object>> hits = readList(rc.getHitsJson());
            List<EvalMetrics.ScoredHit> scoredHits = hits.stream()
                    .map(h -> new EvalMetrics.ScoredHit(
                            h.get("content") == null ? "" : String.valueOf(h.get("content"))))
                    .toList();
            EvalMetrics.CaseScore score = EvalMetrics.scoreCase(spans, matchMode, scoredHits);
            boolean refused = "no_answer".equals(c.getDifficulty()) && hits.isEmpty();
            rows.add(new EvalMetrics.Row(c.getDifficulty(), score.passed(), refused,
                    score.firstHitRank(), score.ndcg5(), rc.getLatencyMs() == null ? 0 : rc.getLatencyMs()));
        }
        Map<String, Object> oldMetrics = fromJson(run.getMetricsJson());
        double oldNdcg = asDouble(oldMetrics.get("ndcg_at_5"));
        Map<String, Object> newMetrics = EvalMetrics.summarize(rows);
        run.setMetricsJson(toJson(newMetrics));
        runMapper.updateById(run);
        double newNdcg = asDouble(newMetrics.get("ndcg_at_5"));
        log.info("eval run 指标重算 runId={} questionCount={} ndcg {} -> {}",
                runId, rows.size(), oldNdcg, newNdcg);
        return Map.of("runId", String.valueOf(runId), "questionCount", rows.size(),
                "oldNdcg", oldNdcg, "newNdcg", newNdcg);
    }

    private static double asDouble(Object value) {
        if (value instanceof Number n) {
            return n.doubleValue();
        }
        if (value == null) {
            return 0.0;
        }
        try {
            return Double.parseDouble(String.valueOf(value));
        } catch (NumberFormatException e) {
            return 0.0;
        }
    }

    private EvalRunView view(EvalRun run, List<EvalRunView.CaseView> cases) {
        return new EvalRunView(run.getId(), run.getDatasetId(), run.getLabel(), run.getStatus(),
                fromJson(run.getConfigJson()), fromJson(run.getMetricsJson()),
                run.getStartedAt(), run.getFinishedAt(), run.getCreatedBy(), cases);
    }

    private static List<Map<String, Object>> compactHits(List<RecallResult.Hit> hits) {
        // 与 trace 共用口径（P1.1-S15 F6）：评测详情沿用全量 content，不做截断
        List<Map<String, Object>> rows = new ArrayList<>(TraceHits.compact(hits, 0));
        // B1-B：contextText 只进 eval_run_case（§7.3：trace 形状不变、不存上下文大文本）
        for (int i = 0; i < rows.size(); i++) {
            RecallResult.Hit hit = hits.get(i);
            Map<String, Object> row = new LinkedHashMap<>(rows.get(i));
            row.put("contextText", hit.contextText());
            row.put("contextChars", hit.contextChars());
            row.put("contextTruncated", hit.contextTruncated());
            row.put("sourceRef", hit.sourceRef());
            row.put("subQueryIndex", hit.subQueryIndex());
            row.put("mergeRank", hit.mergeRank());
            rows.set(i, row);
        }
        return rows;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> fromJson(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            return objectMapper.readValue(json, Map.class);
        } catch (Exception e) {
            return Map.of();
        }
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> readList(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return objectMapper.readValue(json, List.class);
        } catch (Exception e) {
            return List.of();
        }
    }

    private String toJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception e) {
            return null;
        }
    }

    private static Long parseLong(Object value) {
        if (value == null) {
            return null;
        }
        try {
            return Long.valueOf(String.valueOf(value));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static double toDouble(Object value) {
        return value instanceof Number n ? n.doubleValue() : Double.parseDouble(String.valueOf(value));
    }

    private Long currentUid() {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        return auth == null ? null : (Long) auth.getPrincipal();
    }
}