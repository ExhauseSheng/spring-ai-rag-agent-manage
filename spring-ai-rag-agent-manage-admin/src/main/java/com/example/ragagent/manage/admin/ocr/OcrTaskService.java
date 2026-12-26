package com.example.ragagent.manage.admin.ocr;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.example.ragagent.manage.admin.chunk.ParsedDocument;
import com.example.ragagent.manage.admin.document.DocumentMapper;
import com.example.ragagent.manage.admin.document.entity.KbDocument;
import com.example.ragagent.manage.admin.document.parse.ParseTaskService;
import com.example.ragagent.manage.admin.ocr.entity.DocumentOcrPage;
import com.example.ragagent.manage.admin.storage.StorageService;

import jakarta.annotation.PreDestroy;

/**
 * OCR 异步任务（S39 Step 5）：提交幂等 → 渲染 → 逐页识别 → 合并 → 复用切分/向量化。
 *
 * <p><b>OCR 不占本地 GPU</b>（3-A 起引擎为进程内 fake / 企业端点 remote）：不取 GPU 租约、
 * 不驱逐 embedding、不起本地侧车、不做在线抢占/让路。串行由 {@code ocrExecutor}
 *（core=max=1、queue=32，见 AsyncConfig）保证。3-B 已删除整套本地租约/侧车/显存等待机器；
 * 原「抢占 ≥5 次 FAILED」「显存等待 5min」等状态语义随之不存在。</p>
 *
 * <p><b>断点续跑（B3）</b>：每页识别完立即 upsert `document_ocr_page`；任务开始先读页表，
 * 同 content_hash 的页复用、不调引擎，从第一个缺口页继续。`ocr_pages_done` 由页表行数派生
 * （单一来源）。重启接管（takeoverOnStartup）把 RUNNING→PENDING 后，同样从这里续跑。</p>
 *
 * <p><b>超时</b>：PENDING 排队/崩溃由 30min 清扫兜底，RUNNING 执行停滞由 5min 清扫兜底。</p>
 */
@Service
public class OcrTaskService {

    private static final Logger log = LoggerFactory.getLogger(OcrTaskService.class);

    static final String PREEMPT_FAIL_REASON = "在线问答繁忙，OCR 被反复抢占，请在空闲时段重试";
    static final String VRAM_TIMEOUT_REASON = "OCR 显存资源超时（5 分钟）";

    private final DocumentMapper documentMapper;
    private final DocumentOcrPageMapper pageMapper;
    private final StorageService storageService;
    private final OcrStateWriter stateWriter;
    private final OcrDecisionService decisionService;
    private final OcrPageRenderer renderer;
    private final OcrEngine engine;
    private final OcrMarkdownMerger merger;
    private final ParseTaskService parseTaskService;
    private final OcrProperties props;
    private final ThreadPoolTaskExecutor executor;
    private final TransactionTemplate txTemplate;

    /** 进程内存态：force 计划 + 在线抢占计数（重启清零，已知限制，不加表不加列）。 */
    private final Map<Long, Boolean> plans = new ConcurrentHashMap<>();
    private final Map<Long, Integer> preemptCounts = new ConcurrentHashMap<>();

    private final ScheduledExecutorService scheduler =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "ocr-schedulers");
                t.setDaemon(true);
                return t;
            });

    public OcrTaskService(DocumentMapper documentMapper, DocumentOcrPageMapper pageMapper,
                          StorageService storageService,
                          OcrStateWriter stateWriter, OcrDecisionService decisionService,
                          OcrPageRenderer renderer, OcrEngine engine,
                          OcrMarkdownMerger merger, ParseTaskService parseTaskService,
                          OcrProperties props,
                          @Qualifier("ocrExecutor") ThreadPoolTaskExecutor executor,
                          TransactionTemplate txTemplate) {
        this.documentMapper = documentMapper;
        this.pageMapper = pageMapper;
        this.storageService = storageService;
        this.stateWriter = stateWriter;
        this.decisionService = decisionService;
        this.renderer = renderer;
        this.engine = engine;
        this.merger = merger;
        this.parseTaskService = parseTaskService;
        this.props = props;
        this.executor = executor;
        this.txTemplate = txTemplate;
    }

    /**
     * A4：事务内进度重派生失败 —— 与「状态守卫拒绝（409）」严格区分：
     * 前者是服务内部错误（已回滚、可重试），后者是用户操作不允许。
     */
    public static class ProgressRefreshException extends RuntimeException {
        public ProgressRefreshException(Long docId) {
            super("OCR 进度重派生失败（已回滚，可重试）：docId=" + docId);
        }
    }

    /**
     * A4 深审 P2：入队事务因 DB 故障失败，或唤醒异步任务失败。
     *
     * <p>以前这里 `return false` ⇒ {@code retry} 一律抛「状态不允许」409，把服务内部错误说成
     * 用户操作问题。现在按内部错误抛出，由调用方映射 5xx（{@code action} 标明是否已回滚）。</p>
     */
    public static class EnqueueTransactionException extends RuntimeException {
        public EnqueueTransactionException(Long docId, String action, Throwable cause) {
            super("OCR " + action + "失败，可重试：docId=" + docId, cause);
        }
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        if (!props.isEnabled()) {
            return;
        }
        // A4：启动先扫一次，再 60s 周期
        try {
            // P1-4：启动接管 RUNNING（任意陈旧）+ 新近 PENDING（排队/被抢占）；旧的留给清扫
            OcrStateWriter.Takeover takeover =
                    stateWriter.takeoverOnStartup(props.getPendingTimeoutMs());
            if (!takeover.running().isEmpty() || !takeover.pending().isEmpty()) {
                log.warn("OCR 重启接管：RUNNING→PENDING {} 条 / 排队重投 {} 条 docIds={}",
                        takeover.running().size(), takeover.pending().size(), takeover.all());
                for (Long id : takeover.all()) {
                    try {
                        submit(id);
                    } catch (TaskRejectedException e) {
                        log.warn("OCR 重启接管重投队列满，保持 PENDING docId={}", id);
                    }
                }
            }
            int swept = stateWriter.sweepStale();
            if (swept > 0) {
                log.warn("OCR 启动清扫：{} 条停滞任务置 FAILED", swept);
            }
        } catch (Exception e) {
            log.warn("OCR 启动接管/清扫失败：{}", e.getMessage());
        }
        scheduler.scheduleWithFixedDelay(this::sweepQuietly, 60, 60, TimeUnit.SECONDS);
    }

    /**
     * 提交 OCR 任务（上传/手动重试共用）。
     *
     * <p><b>A4 事务边界</b>：{@code markPending*(force) + 删页 + 重派生 done} 跨 {@code document}
     * 与 {@code document_ocr_page} 两张表，必须在一个事务里，否则外部会看到「PENDING 且 done=旧页数」
     * 或「页表已 0 行」的撕裂态。{@code submit} 只能在事务返回（已提交）之后——异步线程一被唤醒
     * 就读 {@code document}，读不到未提交的新态会把任务丢弃。</p>
     *
     * @return false=状态守卫拒绝（重复提交/状态已变）
     * @throws IllegalStateException    在有外层事务时调用（submit 必须在提交后，禁止)
     * @throws ProgressRefreshException 事务内进度重派生失败（已回滚，调用方按 5xx 处理）
     * @throws TaskRejectedException    队列满（调用方必须回滚 document 行 + 对象）
     */
    public boolean enqueue(Long docId, boolean force) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            // 硬保证：外层事务里调用会让 submit 跑在提交之前（异步线程读到旧状态 → 任务被丢弃）
            throw new IllegalStateException(
                    "enqueue 不可在事务内调用：OCR submit 必须在事务提交之后");
        }
        String expectedEngine = OcrEngineVersion.forMode(props.getMode());
        boolean[] flags = new boolean[2];  // [0]=engineChanged, [1]=fullSuccess
        int[] removedPages = new int[1];
        boolean queued;
        try {
            queued = Boolean.TRUE.equals(txTemplate.execute(status -> {
                // 读旧状态与写新状态在同一事务快照内：
                // ① force 全成功文档必须清页缓存才会真重跑；
                // ② 引擎指纹变化（如 fake→vision）也必须清页，保证 fake 产出不会被真实视觉复用。
                KbDocument before = documentMapper.selectById(docId);
                flags[0] = before != null && before.getOcrEngine() != null
                        && !expectedEngine.equals(before.getOcrEngine());
                boolean marked = force
                        ? stateWriter.markPendingForce(docId, expectedEngine)
                        : stateWriter.markPending(docId, expectedEngine);
                if (!marked) {
                    return false;
                }
                flags[1] = before != null && "SUCCESS".equals(before.getStatus())
                        && "SUCCESS".equals(before.getOcrStatus());
                if (flags[1] || flags[0]) {
                    removedPages[0] = pageMapper.deleteByDoc(docId);
                    // P3：markPending(Force) 已按旧页数派生过 done；删页后必须立即重派生回真实行数，
                    // 否则 PENDING 窗口内会出现 done=旧页数 / 页表 0 行。不许把删除挪到派生之前。
                    if (!stateWriter.refreshDoneFromPages(docId)) {
                        // 回滚，让外部看不到半截态；异常类型与「状态守卫拒绝(409)」严格区分（§6 第 4 条）
                        status.setRollbackOnly();
                        throw new ProgressRefreshException(docId);
                    }
                }
                return true;
            }));
        } catch (ProgressRefreshException e) {
            log.error("OCR 入队失败：清页后进度重派生失败（已回滚）docId={}", docId, e);
            throw e;
        } catch (RuntimeException e) {
            log.error("OCR 入队事务失败（已回滚）docId={} force={}", docId, force, e);
            throw new EnqueueTransactionException(docId, "入队事务（已回滚）", e);
        }
        if (!queued) {
            return false;
        }
        if (removedPages[0] > 0) {
            log.info("OCR 页缓存清理 {} 页 docId={} reason={}", removedPages[0], docId,
                    flags[0] ? "engine-changed→" + expectedEngine : "force-full-success");
        }
        // 到这里事务已提交，才允许唤醒异步任务
        plans.put(docId, force);
        try {
            submit(docId);
        } catch (TaskRejectedException e) {
            // 队列满：调用方会回滚行/对象；这里清内存计划，避免残留（保持 429 语义）
            plans.remove(docId);
            throw e;
        } catch (RuntimeException e) {
            // 深审建议 2：executor 未初始化等非 TaskRejected 运行时异常也不许留下脏计划
            plans.remove(docId);
            throw new EnqueueTransactionException(docId, "任务提交（入队已提交）", e);
        }
        return true;
    }

    private void submit(Long docId) {
        executor.execute(() -> run(docId));
    }

    public void retry(Long docId) {
        if (!enqueue(docId, true)) {
            throw new IllegalStateException(
                    "当前文档状态不允许重新识别（需 SUCCESS/FAILED，或 PARSING 且 OCR 未排队/未在运行）");
        }
    }

    private void run(Long docId) {
        KbDocument doc = documentMapper.selectById(docId);
        if (doc == null || !"PARSING".equals(doc.getStatus())
                || !"PENDING".equals(doc.getOcrStatus())) {
            log.warn("OCR 任务丢弃（状态已变）docId={}", docId);
            plans.remove(docId);
            preemptCounts.remove(docId);
            return;
        }
        try {
            // 批 3-A A1：不再进入 GPU 租约/侧车生命周期（beginDocument 也属于旧租约状态机）。
            byte[] bytes;
            try (InputStream in = storageService.load(doc.getStoredPath())) {
                bytes = in.readAllBytes();
            }
            boolean force = Boolean.TRUE.equals(plans.get(docId));
            OcrDecision decision = decisionService.decide(doc.getExt(), bytes, force ? "force" : "auto");
            log.info("event=ocr_decision docId={} ext={} mode={} needOcr={} {} reason={} policy={}",
                    docId, doc.getExt(), force ? "force" : "auto", decision.needOcr(),
                    decision.logFields(), decision.reason(), OcrDecisionService.POLICY);
            if (!decision.needOcr() || decision.pages().isEmpty()) {
                // A1-c：判定变了（force 上传后重启退化 auto / 文字层突然够用）不落 FAILED，
                // 回退文字层解析——否则这份文档在「其实不需要 OCR」的情况下永远 FAILED。
                boolean cleared = stateWriter.markNoOcrNeeded(docId);
                log.warn("event=ocr_decision_changed docId={} action=text-layer-parse reason={} cleared={}",
                        docId, decision.reason(), cleared);
                if (cleared) {
                    parseTaskService.submit(docId);
                }
                cleanupPlan(docId);
                return;
            }
            List<OcrPageRenderer.PageImage> images =
                    renderer.render(doc.getExt(), bytes, decision.pages(), engine.renderDpi());
            if (images.isEmpty()) {
                stateWriter.markFailed(docId, "OCR 无可识别页");
                cleanupPlan(docId);
                return;
            }
            // B3：先读页缓存并算本页图指纹；同指纹页复用，不调侧车
            List<Integer> pageNos = new ArrayList<>(images.size());
            Map<Integer, String> hashes = new HashMap<>();
            Set<Integer> reusablePages = new HashSet<>();
            Map<Integer, OcrPageResult> results = new HashMap<>();
            Map<Integer, String> fidelityReasons = new java.util.TreeMap<>();
            Set<Integer> decidedPages = new HashSet<>(decision.pages());
            List<DocumentOcrPage> cachedRows = pageMapper.selectByDoc(docId);
            // A1-a 配套：force→auto 等策略切换后，页表里「不在本次 pages 内」的旧行必须删掉，
            // 否则 ocr_pages_done（行数派生）会大于 ocr_pages_total，前端出现 x>y。
            List<Integer> stalePages = new ArrayList<>();
            for (DocumentOcrPage row : cachedRows) {
                if (!decidedPages.contains(row.getPageNo())) {
                    stalePages.add(row.getPageNo());
                }
            }
            if (!stalePages.isEmpty()) {
                int removed = pageMapper.deleteByDocNotInPages(docId, decision.pages());
                if (!stateWriter.refreshDoneFromPages(docId)) {
                    // 只观测：状态若已变，后面的 markRunning 守卫会兜底，这里不改变控制流
                    log.warn("OCR 清理陈旧页行后进度重派生失败（状态已变？）docId={}", docId);
                }
                log.info("OCR 清理陈旧页行 docId={} removed={} stale={} pages={}",
                        docId, removed, stalePages, decision.pages());
                List<DocumentOcrPage> remain = new ArrayList<>(cachedRows.size());
                for (DocumentOcrPage row : cachedRows) {
                    if (decidedPages.contains(row.getPageNo())) {
                        remain.add(row);
                    }
                }
                cachedRows = remain;
            }
            Map<Integer, DocumentOcrPage> existingByPage = OcrResumePlanner.byPage(cachedRows);
            for (OcrPageRenderer.PageImage image : images) {
                pageNos.add(image.pageNo());
                String hash = OcrPageHash.sha256Hex(image.png());
                hashes.put(image.pageNo(), hash);
                DocumentOcrPage cached = existingByPage.get(image.pageNo());
                if (OcrResumePlanner.isReusable(cached, hash)) {
                    reusablePages.add(image.pageNo());
                    String cachedMarkdown = cached.getMarkdown() == null || cached.getMarkdown().isBlank()
                            ? cached.getText() : cached.getMarkdown();
                    OcrPageResult cachedResult = new OcrPageResult(
                            image.pageNo(), cachedMarkdown == null ? "" : cachedMarkdown, 0L);
                    results.put(image.pageNo(), cachedResult);
                    // P2-a：续跑复用的页也必须过保真复核——否则上次的 needs-review 会在
                    // 本次 SUCCESS + ocr_fail_reason=null 中凭空消失（等于静默入库）。
                    reviewFidelity(doc, bytes, image.pageNo(), cachedResult.markdown(),
                            decision.pageQuality(), fidelityReasons);
                }
            }
            // 从第一个缺口页继续；无缺口时等价 max(page_no)+1
            int processed = OcrResumePlanner.firstPendingIndex(pageNos, reusablePages);
            if (processed > 0) {
                log.info("OCR 续跑 docId={} 复用已完成页={}/{} 起始页={}", docId,
                        reusablePages.size(), images.size(),
                        processed < images.size() ? images.get(processed).pageNo() : "无（全部已完成）");
            }
            // OCR 引擎为「进程内 fake / 企业端点 remote」，**不占本地 GPU**：不取租约、
            // 不驱逐 embedding、不起本地侧车、不做在线抢占/让路；串行由
            // ocrExecutor(core=max=1, queue=32，见 AsyncConfig) 保证。
            if (!stateWriter.markRunning(docId, images.size())) {
                cleanupPlan(docId);
                return;
            }
            while (processed < images.size()) {
                OcrPageRenderer.PageImage image = images.get(processed);
                if (reusablePages.contains(image.pageNo())) {
                    // 缺口之后的已成功页：复用缓存，不调引擎
                    processed++;
                    continue;
                }
                OcrPageResult pageResult = ocrWithRetry(docId, image);
                if (pageResult != null) {
                    reviewFidelity(doc, bytes, image.pageNo(), pageResult.markdown(),
                            decision.pageQuality(), fidelityReasons);
                    // 最小契约只有 markdown：text=markdown，is_table 由 GFM 表格推导；
                    // 每页识别完立即 upsert（不是全跑完再批量写）；content_hash 判等复用
                    pageMapper.upsert(toPageRow(docId, image, pageResult,
                            hashes.get(image.pageNo())));
                    results.put(image.pageNo(), pageResult);
                }
                processed++;
                // 进度只由 V16 页表行数派生（单一来源）
                if (!stateWriter.syncProgress(docId)) {
                    return;
                }
            }

            List<Integer> missingPages = OcrResumePlanner.missingPages(pageNos, results.keySet());
            if (results.isEmpty()) {
                stateWriter.markFailed(docId, "OCR 识别失败：全部 " + images.size() + " 页失败");
                cleanupPlan(docId);
                return;
            }
            String ocrStatus = missingPages.isEmpty() ? "SUCCESS" : "PARTIAL";
            String failReason = missingPages.isEmpty() ? null
                    : "部分页识别失败：第 " + missingPages + " 页";
            String fidelitySummary = fidelitySummary(fidelityReasons);
            // 保真原因必须跟着 replaceChunksAndComplete 的同一条 UPDATE 一起写入：
            // indexParsed 会用这个值写 ocr_fail_reason（成功分支传 null 会置空，绝不能再单独 UPDATE）。
            String effectiveFailReason = combineOcrFailReason(failReason, fidelitySummary);
            if (!fidelitySummary.isEmpty()
                    && props.getVision().getFidelity().isBlockOnReview()) {
                // 阻断入库：同一个 UPDATE 写 status=FAILED + ocr_status（仍 SUCCESS/PARTIAL，绝不冒充失败页）。
                stateWriter.markFidelityBlocked(docId, effectiveFailReason, ocrStatus);
                cleanupPlan(docId);
                return;
            }
            ParsedDocument parsed = merger.assemble(doc.getExt(), bytes, decision.totalPages(),
                    decision.pages(), results);
            stateWriter.syncProgress(docId);
            try {
                parseTaskService.indexParsed(docId, parsed, ocrStatus, effectiveFailReason);
                log.info("OCR 完成 docId={} status={} pages={} completed={} missing={} fidelityReview={}",
                        docId, ocrStatus, images.size(), results.size(), missingPages.size(),
                        fidelitySummary.isEmpty() ? "none" : fidelitySummary);
            } catch (Exception e) {
                log.warn("OCR 成功但入库失败 docId={} reason={}", docId, e.getMessage());
                stateWriter.markIndexFailed(docId, "OCR 已识别但切分/向量化失败：" + e.getMessage(), ocrStatus);
            }
            cleanupPlan(docId);
        } catch (Exception e) {
            log.warn("OCR 任务异常 docId={} reason={}", docId, e.getMessage());
            stateWriter.markFailed(docId, "OCR 任务异常：" + e.getMessage());
            cleanupPlan(docId);
        }
    }

    /** 页级保真复核（仅 vision 模式；fake/remote 不改既有语义）。 */
    private void reviewFidelity(KbDocument doc, byte[] bytes, int pageNo, String text,
                                Map<Integer, OcrPageClassifier.PageQuality> pageQuality,
                                Map<Integer, String> reasonsOut) {
        if (props.getMode() != OcrProperties.Mode.VISION) {
            return;
        }
        String textLayer = textLayerForReview(bytes, doc.getExt(), pageNo, pageQuality);
        OcrFidelityChecker.Result result = OcrFidelityChecker.check(text, textLayer, props.getVision());
        if (result.reviewRequired()) {
            reasonsOut.put(pageNo, result.reasonCode());
            log.warn("OCR 保真复核 needs-review docId={} page={} reason={} lenRatio={} numMissing={}",
                    doc.getId(), pageNo, result.reasonCode(),
                    String.format(java.util.Locale.ROOT, "%.3f", result.lenRatio()),
                    result.numMissing());
        }
    }

    /**
     * 保真复核的标准答案只能来自 {@code CLEAR_TEXT} 页（A1 §5）：噪声页的文字层会把
     * {@code check()} 推进 B 类对照，系统性误报 {@code NUMBER_MISSING}/{@code LEN_SUSPECT}，
     * 把“标记”变成“狼来了”。返回 null ⇒ 走 {@code NO_TEXT_LAYER} 跳过（不算失败）。
     */
    static String textLayerForReview(byte[] bytes, String ext, int pageNo,
                                     Map<Integer, OcrPageClassifier.PageQuality> pageQuality) {
        OcrPageClassifier.PageQuality quality =
                pageQuality == null ? null : pageQuality.get(pageNo);
        if (quality != OcrPageClassifier.PageQuality.CLEAR_TEXT) {
            return null;
        }
        return OcrFidelityChecker.textLayerOf(ext, bytes, pageNo);
    }

    /**
     * 把「页级失败原因」与「保真复核前缀」合成一个值，随同一次 UPDATE 写入：
     * <ul>
     *   <li>两者都空 → null（全 OK，保持“成功=无话可说”）；</li>
     *   <li>仅页级失败 → 原文案一字不改；</li>
     *   <li>仅 needs-review → {@code fidelity-review: ...}（ocr_status 仍 SUCCESS）；</li>
     *   <li>两者都有 → {@code 部分页识别失败：第 [3] 页；fidelity-review: p5:LOW_QUALITY}
     *       （全角分号，页级失败文案在前）；</li>
     * </ul>
     * 500 字截断时保 {@code fidelity-review:} 前缀（先截页级失败文案）。
     */
    static String combineOcrFailReason(String pageFailure, String fidelitySummary) {
        String add = fidelitySummary == null ? "" : fidelitySummary.strip();
        String head = pageFailure == null ? "" : pageFailure.strip();
        if (add.isEmpty()) {
            return head.isEmpty() ? null : head;
        }
        if (add.length() > 500) {
            add = add.substring(0, 500);
        }
        if (head.isEmpty()) {
            return add;
        }
        String separator = "；";
        int room = 500 - add.length() - separator.length();
        if (room <= 0) {
            return add;
        }
        String headPart = head.length() <= room ? head : head.substring(0, room);
        return headPart + separator + add;
    }

    /** {@code fidelity-review: p3:LOW_QUALITY; p5:NUMBER_MISSING}（页号升序；空=无）。 */
    static String fidelitySummary(Map<Integer, String> reasons) {
        if (reasons == null || reasons.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder("fidelity-review: ");
        boolean first = true;
        for (Map.Entry<Integer, String> e : reasons.entrySet()) {
            if (!first) {
                sb.append("; ");
            }
            sb.append('p').append(e.getKey()).append(':').append(e.getValue());
            first = false;
        }
        return sb.toString();
    }

    /** 落库行转换（包内可见便于单测）：text=markdown；is_table 由 GFM 分隔行推导。 */
    static DocumentOcrPage toPageRow(Long docId, OcrPageRenderer.PageImage image,
                                     OcrPageResult result, String hash) {
        DocumentOcrPage row = new DocumentOcrPage();
        row.setId(IdWorker.getId());
        row.setDocId(docId);
        row.setPageNo(image.pageNo());
        String markdown = result.markdown() == null ? "" : result.markdown();
        row.setText(markdown);
        row.setMarkdown(markdown);
        row.setIsTable(hasMarkdownTable(markdown));
        row.setContentHash(hash);
        return row;
    }

    private OcrPageResult ocrWithRetry(Long docId, OcrPageRenderer.PageImage image) {
        for (int attempt = 1; attempt <= props.getPageRetries(); attempt++) {
            try {
                return engine.recognize(new OcrPageRequest(
                        image.pageNo(), image.png(), "image/png", null));
            } catch (Exception e) {
                boolean retryable = !(e instanceof OcrEngineException)
                        || ((OcrEngineException) e).isRetryable();
                log.warn("OCR 页失败 docId={} page={} engine={} attempt={}/{} retryable={} reason={}",
                        docId, image.pageNo(), engine.name(), attempt, props.getPageRetries(),
                        retryable, e.getMessage());
                if (!retryable) {
                    // B1：远端 4xx（除 429）/已关闭等重试无意义，立即停止页级重试
                    log.warn("OCR 页不可重试，停止重试 docId={} page={} reason={}",
                            docId, image.pageNo(), e.getMessage());
                    return null;
                }
                if (attempt < props.getPageRetries()) {
                    sleep(attempt == 1 ? 1000L : 4000L);
                }
            }
        }
        return null;
    }

    /** 保守的 GFM 表格探测：上一行含 '|'，本行是仅由 | - : 空白组成且含 '-' 的分隔行。 */
    static boolean hasMarkdownTable(String markdown) {
        if (markdown == null || markdown.isBlank()) {
            return false;
        }
        String[] lines = markdown.split("\n", -1);
        for (int i = 0; i + 1 < lines.length; i++) {
            if (!lines[i].contains("|")) {
                continue;
            }
            String separator = lines[i + 1].strip();
            if (separator.contains("-") && separator.matches("[|:\\-\\s]+")) {
                return true;
            }
        }
        return false;
    }

    private void scheduleRetry(Long docId) {
        scheduler.schedule(() -> {
            try {
                KbDocument doc = documentMapper.selectById(docId);
                if (doc != null && "PARSING".equals(doc.getStatus())
                        && "PENDING".equals(doc.getOcrStatus())) {
                    submit(docId);
                }
            } catch (TaskRejectedException e) {
                log.warn("OCR 重试队列满，保持 PENDING docId={}", docId);
            } catch (Exception e) {
                log.warn("OCR 重试调度失败 docId={} reason={}", docId, e.getMessage());
            }
        }, 5, TimeUnit.SECONDS);
    }

    private void sweepQuietly() {
        try {
            int swept = stateWriter.sweepStale();
            if (swept > 0) {
                log.warn("OCR 定时清扫：{} 条停滞任务置 FAILED", swept);
            }
        } catch (Exception e) {
            log.warn("OCR 定时清扫失败：{}", e.getMessage());
        }
    }

    private void cleanupPlan(Long docId) {
        plans.remove(docId);
        preemptCounts.remove(docId);
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @PreDestroy
    public void shutdown() {
        scheduler.shutdownNow();
    }
}