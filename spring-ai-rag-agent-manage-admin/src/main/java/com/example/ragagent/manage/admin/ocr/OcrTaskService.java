package com.example.ragagent.manage.admin.ocr;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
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

import com.example.ragagent.manage.admin.chunk.ParsedDocument;
import com.example.ragagent.manage.admin.document.DocumentMapper;
import com.example.ragagent.manage.admin.document.entity.KbDocument;
import com.example.ragagent.manage.admin.document.parse.ParseTaskService;
import com.example.ragagent.manage.admin.storage.StorageService;

import jakarta.annotation.PreDestroy;

/**
 * OCR 异步任务（S39 Step 5）：提交幂等 → 渲染 → 租约内逐页识别 → 合并 → 复用切分/向量化。
 *
 * <p><b>抢占（A1）</b>：只有 worker 在页边界检查；有在线问答 → 停侧车/等显存/重暖 →
 * 任务回 PENDING（进度清零，v1 无页缓存）；同一文档在线抢占 ≥5 次 → FAILED
 * 「在线问答繁忙，OCR 被反复抢占，请在空闲时段重试」，与“显存超时”区分。</p>
 *
 * <p><b>等待（A1/A4）</b>：5s 轮询超时只作废本次租约、任务回 PENDING；显存等待累计 5min
 * 才 FAILED；PENDING 排队/崩溃由 30min 清扫兜底，RUNNING 执行停滞由 5min 清扫兜底。</p>
 */
@Service
public class OcrTaskService {

    private static final Logger log = LoggerFactory.getLogger(OcrTaskService.class);

    static final String PREEMPT_FAIL_REASON = "在线问答繁忙，OCR 被反复抢占，请在空闲时段重试";
    static final String VRAM_TIMEOUT_REASON = "OCR 显存资源超时（5 分钟）";

    private final DocumentMapper documentMapper;
    private final StorageService storageService;
    private final OcrStateWriter stateWriter;
    private final OcrDecisionService decisionService;
    private final OcrPageRenderer renderer;
    private final OcrSidecarClient client;
    private final OcrMarkdownMerger merger;
    private final ParseTaskService parseTaskService;
    private final OcrLeaseService leaseService;
    private final OnlineActivityTracker activity;
    private final VramWaitTracker vramWaitTracker;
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

    public OcrTaskService(DocumentMapper documentMapper, StorageService storageService,
                          OcrStateWriter stateWriter, OcrDecisionService decisionService,
                          OcrPageRenderer renderer, OcrSidecarClient client,
                          OcrMarkdownMerger merger, ParseTaskService parseTaskService,
                          OcrLeaseService leaseService, OnlineActivityTracker activity,
                          VramWaitTracker vramWaitTracker, OcrProperties props,
                          @Qualifier("ocrExecutor") ThreadPoolTaskExecutor executor) {
        this.documentMapper = documentMapper;
        this.storageService = storageService;
        this.stateWriter = stateWriter;
        this.decisionService = decisionService;
        this.renderer = renderer;
        this.client = client;
        this.merger = merger;
        this.parseTaskService = parseTaskService;
        this.leaseService = leaseService;
        this.activity = activity;
        this.vramWaitTracker = vramWaitTracker;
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
        boolean queued = force
                ? stateWriter.markPendingForce(docId, OcrEngineVersion.CURRENT)
                : stateWriter.markPending(docId, OcrEngineVersion.CURRENT);
        if (!queued) {
            return false;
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
            throw new IllegalStateException("文档状态不允许重识别（需 SUCCESS/FAILED）");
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
            leaseService.beginDocument();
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
            Map<Integer, OcrSidecarClient.PageResult> results = new HashMap<>();
            List<Integer> failedPages = new ArrayList<>();
            int success = 0;
            int processed = 0;
            boolean doneAll = false;
            boolean runningMarked = false;
            while (!doneAll) {
                OcrLeaseService.LeaseOutcome outcome = leaseService.acquire();
                if (!outcome.granted()) {
                    if (outcome.vramTimeout()) {
                        stateWriter.markFailed(docId, VRAM_TIMEOUT_REASON);
                        cleanupPlan(docId);
                    } else if (outcome.busy()) {
                        long now = System.currentTimeMillis();
                        if (outcome.vramShort()) {
                            long waited = vramWaitTracker.noteShort(docId, now);
                            if (waited >= props.getPendingTimeoutMs()) {
                                stateWriter.markFailed(docId, VRAM_TIMEOUT_REASON);
                                cleanupPlan(docId);
                                return;
                            }
                            log.info("OCR 显存不足累计 {}ms（阈值 {}ms）docId={}",
                                    waited, props.getPendingTimeoutMs(), docId);
                        } else {
                            // 有流量让路不累计显存等待
                            vramWaitTracker.clear(docId);
                        }
                        // 关键：先写回 PENDING 再重投；RUNNING 状态下重投会被守卫静默丢弃
                        stateWriter.markWaitingPending(docId);
                        log.info("OCR 让路等待（回到 PENDING，重新从第 1 页开始）docId={} reason={}",
                                docId, outcome.reason());
                        scheduleRetry(docId);
                    } else {
                        stateWriter.markFailed(docId, outcome.reason());
                        cleanupPlan(docId);
                    }
                    return;
                }
                vramWaitTracker.clear(docId);
                try {
                    if (!runningMarked) {
                        // RUNNING 只在真正拿到租约后才成立（P1-1）
                        if (!stateWriter.markRunning(docId, images.size())) {
                            cleanupPlan(docId);
                            return;
                        }
                        runningMarked = true;
                    }
                    while (processed < images.size()) {
                        if (leaseService.shouldPreempt()) {
                            int count = preemptCounts.merge(docId, 1, Integer::sum);
                            log.warn("OCR 在线抢占 docId={} preemptCount={} pagesDone={} inFlight={} lastChatAt={}",
                                    docId, count, processed, activity.inFlight(), activity.lastChatAt());
                            if (count >= 5) {
                                stateWriter.markPreemptFailed(docId, PREEMPT_FAIL_REASON);
                                cleanupPlan(docId);
                            } else {
                                stateWriter.markPreemptedPending(docId);
                                log.info("OCR 抢占让路回 PENDING，重新从第 1 页开始 docId={} preemptCount={}",
                                        docId, count);
                                scheduleRetry(docId);
                            }
                            return;
                        }
                        OcrPageRenderer.PageImage image = images.get(processed);
                        OcrSidecarClient.PageResult result = ocrWithRetry(docId, image);
                        if (result != null) {
                            results.put(image.pageNo(), result);
                            success++;
                        } else {
                            failedPages.add(image.pageNo());
                        }
                        processed++;
                        if (!stateWriter.progress(docId, processed)) {
                            return;
                        }
                        if (leaseService.leaseLimitReached()) {
                            break;
                        }
                    }
                } finally {
                    leaseService.release();
                }
                doneAll = processed >= images.size();
            }

            if (success == 0) {
                stateWriter.markFailed(docId, "OCR 识别失败：全部 " + images.size() + " 页失败");
                cleanupPlan(docId);
                return;
            }
            String ocrStatus = failedPages.isEmpty() ? "SUCCESS" : "PARTIAL";
            String failReason = failedPages.isEmpty() ? null
                    : "部分页识别失败：第 " + failedPages + " 页";
            ParsedDocument parsed = merger.assemble(doc.getExt(), bytes, decision.totalPages(),
                    decision.pages(), results);
            stateWriter.progress(docId, images.size());
            try {
                parseTaskService.indexParsed(docId, parsed, ocrStatus, failReason);
                log.info("OCR 完成 docId={} status={} pages={} success={} failed={}",
                        docId, ocrStatus, images.size(), success, failedPages.size());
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

    private OcrSidecarClient.PageResult ocrWithRetry(Long docId, OcrPageRenderer.PageImage image) {
        for (int attempt = 1; attempt <= props.getPageRetries(); attempt++) {
            try {
                return client.ocr(image.pageNo(), image.png());
            } catch (Exception e) {
                log.warn("OCR 页失败 docId={} page={} attempt={}/{} reason={}",
                        docId, image.pageNo(), attempt, props.getPageRetries(), e.getMessage());
                if (attempt < props.getPageRetries()) {
                    sleep(attempt == 1 ? 1000L : 4000L);
                }
            }
        }
        return null;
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
        vramWaitTracker.clear(docId);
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