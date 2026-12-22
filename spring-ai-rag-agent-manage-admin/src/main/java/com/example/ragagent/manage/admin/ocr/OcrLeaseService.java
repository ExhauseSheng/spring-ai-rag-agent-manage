package com.example.ragagent.manage.admin.ocr;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.example.ragagent.manage.admin.gpu.GpuBudgetGuard;
import com.example.ragagent.manage.admin.gpu.GpuPurpose;
import com.example.ragagent.manage.admin.gpu.GpuSnapshot;

/**
 * OCR 租约（S39）：空闲优先取、分时占用、抢占让路、释放后确认显存回来再重暖。
 *
 * <p>只有 {@code ocrExecutor} worker 调用取/放；请求线程只读 {@link #isExclusive()} 并
 * 在独占窗口短暂等待（强制租约超时才 503）。</p>
 */
@Component
public class OcrLeaseService {

    private static final Logger log = LoggerFactory.getLogger(OcrLeaseService.class);

    public record LeaseOutcome(boolean granted, boolean busy, boolean vramTimeout,
                               boolean vramShort, String reason) {
        static LeaseOutcome ofGranted() {
            return new LeaseOutcome(true, false, false, false, null);
        }

        static LeaseOutcome ofBusy(String reason) {
            return new LeaseOutcome(false, true, false, false, reason);
        }

        /** 显存不足导致的让路：由任务层按 docId 累计 5min，超时才落“显存超时”。 */
        static LeaseOutcome ofVramShort(String reason) {
            return new LeaseOutcome(false, true, false, true, reason);
        }

        static LeaseOutcome ofVramTimeout(String reason) {
            return new LeaseOutcome(false, false, true, false, reason);
        }

        static LeaseOutcome ofFailed(String reason) {
            return new LeaseOutcome(false, false, false, false, reason);
        }
    }

    private final OcrProperties props;
    private final GpuBudgetGuard guard;
    private final OcrSidecarLauncher launcher;
    private final OnlineActivityTracker activity;
    private final EmbeddingWarmer warmer;

    private volatile boolean exclusive = false;
    private volatile long leaseStartMs = 0L;
    private volatile int pagesInLease = 0;
    private volatile long firstBusyAt = 0L;
    private volatile long vramWaitStart = 0L;

    public OcrLeaseService(OcrProperties props, GpuBudgetGuard guard,
                           OcrSidecarLauncher launcher, OnlineActivityTracker activity,
                           EmbeddingWarmer warmer) {
        this.props = props;
        this.guard = guard;
        this.launcher = launcher;
        this.activity = activity;
        this.warmer = warmer;
    }

    /** 每个文档任务开始时重置等待/让路计时（避免跨文档继承 5min/10min 计时）。 */
    public synchronized void beginDocument() {
        firstBusyAt = 0L;
        vramWaitStart = 0L;
    }

    /** worker 线程：尝试取租约（空闲优先 + 饥饿兜底）。 */
    public synchronized LeaseOutcome acquire() {
        long now = System.currentTimeMillis();
        boolean idle = activity.isIdle(now, props.getIdleMs());
        if (!idle) {
            if (firstBusyAt == 0L) {
                firstBusyAt = now;
            }
            boolean starved = now - firstBusyAt >= props.getStarvationMs()
                    && activity.effectiveInFlight(now) == 0;
            if (!starved) {
                return LeaseOutcome.ofBusy("等待检索空闲");
            }
            log.warn("OCR 饥饿兜底：连续让路 {}ms，强制取租约（inFlight=0）",
                    now - firstBusyAt);
        }
        firstBusyAt = 0L;

        // 数值契约：调用方必须传 requiredMib=3214（OcrProperties.getRequiredMib()），
        // margin 由 guard/threshold 统一加；若传 3514，阈值会变 3814，正常机器直接被拒。
        int threshold = props.getRequiredMib() + props.getMarginMib();
        // 传 requiredMib=3214（不是 3514），guard 内部自己加 margin。
        if (!guard.tryAcquire(GpuPurpose.OCR, "ocr-lease", props.getRequiredMib())) {
            int rewarm = guard.evictEmbedding(GpuPurpose.OCR);
            long deadline = now + props.getFreeRestoreTimeoutMs();
            boolean enough = false;
            GpuSnapshot fresh = null;
            while (System.currentTimeMillis() < deadline) {
                fresh = guard.refreshNow(GpuPurpose.OCR);
                if (fresh.hostFreeMib() != null && fresh.hostFreeMib() >= threshold) {
                    enough = true;
                    break;
                }
                sleep(100L);
            }
            if (!enough) {
                if (vramWaitStart == 0L) {
                    vramWaitStart = now;
                }
                if (now - vramWaitStart >= props.getPendingTimeoutMs()) {
                    return LeaseOutcome.ofVramTimeout("OCR 显存资源超时（5 分钟）");
                }
                log.info("OCR 暂缓：驱逐后显存仍未达 {}MiB（rewarm={}ms hostFree={}），任务保持 PENDING",
                        threshold, rewarm, fresh == null ? null : fresh.hostFreeMib());
                return LeaseOutcome.ofVramShort("等待显卡资源");
            }
        }
        vramWaitStart = 0L;

        OcrSidecarLauncher.LaunchResult launched = launcher.startAndWait();
        if (!launched.ready()) {
            return LeaseOutcome.ofFailed(launched.reason());
        }
        exclusive = true;
        leaseStartMs = System.currentTimeMillis();
        pagesInLease = 0;
        return LeaseOutcome.ofGranted();
    }

    /** 本页处理完调用；返回 true 表示已达租约上限（正常让出，不计抢占）。 */
    public boolean leaseLimitReached() {
        pagesInLease++;
        long elapsed = System.currentTimeMillis() - leaseStartMs;
        return pagesInLease >= props.getLeaseMaxPages() || elapsed >= props.getLeaseMaxMs();
    }

    /** 在线抢占判定：有在飞问答或最近 15s 有问答。 */
    public boolean shouldPreempt() {
        long now = System.currentTimeMillis();
        return exclusive && (activity.effectiveInFlight(now) > 0
                || now - activity.lastChatAt() < props.getIdleMs());
    }

    public boolean isExclusive() {
        return exclusive;
    }

    /** 请求线程：独占/重暖窗口最多等待，超时由调用方 503。 */
    public boolean awaitOnlineReady(long timeoutMs) {
        if (!exclusive) {
            return true;
        }
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (!exclusive) {
                return true;
            }
            sleep(50L);
        }
        return !exclusive;
    }

    /**
     * worker 线程释放：停侧车 → 等 hostFree≥3400（≤5s）→ 成功才重暖（≤5s）。
     * 超时只 WARN 跳过重暖；不阻塞下一次在线请求（自然冷启）。
     *
     * @return 显存是否确认归还
     */
    public boolean release() {
        if (!exclusive) {
            return true;
        }
        boolean freed = launcher.stopAndAwaitFree();
        // 先清独占：在线问答只需等“侧车停+显存回”（≤5s），重暖自身就是 embedding 加载，
        // 与随后的在线请求并发是安全的；否则正常路径也会因 5s+5s 超 6s 而被迫 503。
        exclusive = false;
        if (freed) {
            warmer.warm();
        } else {
            log.warn("OCR 释放后显存未按时归还，跳过重暖（下一次在线请求自然冷启）");
        }
        leaseStartMs = 0L;
        pagesInLease = 0;
        guard.release();
        return freed;
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}