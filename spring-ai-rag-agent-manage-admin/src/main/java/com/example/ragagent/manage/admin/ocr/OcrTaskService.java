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
                          @Qualifier("ocrExecutor") ThreadPoolTaskExecutor executor) {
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
     * @return false=状态守卫拒绝（重复提交/状态已变）
     * @throws TaskRejectedException 队列满（调用方必须回滚 document 行 + 对象）
     */
    public boolean enqueue(Long docId, boolean force) {
        // force 重识别前先读旧状态：全成功文档必须清页缓存才会真重跑；
        // PARTIAL/FAILED 保留缓存用于断点续跑（状态守卫通过后再清，避免清完却被拒绝）。
        KbDocument before = force ? documentMapper.selectById(docId) : null;
        boolean queued = force
                ? stateWriter.markPendingForce(docId, OcrEngineVersion.CURRENT)
                : stateWriter.markPending(docId, OcrEngineVersion.CURRENT);
        if (!queued) {
            return false;
        }
        if (before != null && "SUCCESS".equals(before.getStatus())
                && "SUCCESS".equals(before.getOcrStatus())) {
            int removed = pageMapper.deleteByDoc(docId);
            // P3：markPendingForce 已按旧页数派生过 done；删页后必须立即重派生回真实行数（0），
            // 否则 PENDING 窗口内会出现 done=旧页数 / 页表 0 行。不许把删除挪到派生之前。
            if (!stateWriter.refreshDoneFromPages(docId)) {
                log.warn("OCR 清页后进度重派生失败（状态已变？）docId={}", docId);
            }
            log.info("OCR 手动重识别（全成功文档）：清理页缓存 {} 页 docId={}", removed, docId);
        }
        plans.put(docId, force);
        try {
            submit(docId);
        } catch (TaskRejectedException e) {
            // 队列满：调用方会回滚行/对象；这里清内存计划，避免残留
            plans.remove(docId);
            throw e;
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
            log.info("OCR 决策 docId={} mode={} needOcr={} pages={} reason={}",
                    docId, force ? "force" : "auto", decision.needOcr(), decision.pages(),
                    decision.reason());
            if (!decision.needOcr() || decision.pages().isEmpty()) {
                stateWriter.markFailed(docId, "OCR 决策变化：当前无需识别");
                cleanupPlan(docId);
                return;
            }
            List<OcrPageRenderer.PageImage> images =
                    renderer.render(doc.getExt(), bytes, decision.pages());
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
            Map<Integer, DocumentOcrPage> existingByPage =
                    OcrResumePlanner.byPage(pageMapper.selectByDoc(docId));
            for (OcrPageRenderer.PageImage image : images) {
                pageNos.add(image.pageNo());
                String hash = OcrPageHash.sha256Hex(image.png());
                hashes.put(image.pageNo(), hash);
                DocumentOcrPage cached = existingByPage.get(image.pageNo());
                if (OcrResumePlanner.isReusable(cached, hash)) {
                    reusablePages.add(image.pageNo());
                    String cachedMarkdown = cached.getMarkdown() == null || cached.getMarkdown().isBlank()
                            ? cached.getText() : cached.getMarkdown();
                    results.put(image.pageNo(), new OcrPageResult(
                            image.pageNo(), cachedMarkdown == null ? "" : cachedMarkdown, 0L));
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
            ParsedDocument parsed = merger.assemble(doc.getExt(), bytes, decision.totalPages(),
                    decision.pages(), results);
            stateWriter.syncProgress(docId);
            try {
                parseTaskService.indexParsed(docId, parsed, ocrStatus, failReason);
                log.info("OCR 完成 docId={} status={} pages={} completed={} missing={}",
                        docId, ocrStatus, images.size(), results.size(), missingPages.size());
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