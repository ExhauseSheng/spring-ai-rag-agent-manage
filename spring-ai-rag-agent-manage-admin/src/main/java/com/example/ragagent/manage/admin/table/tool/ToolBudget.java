package com.example.ragagent.manage.admin.table.tool;

import java.util.function.LongSupplier;

/**
 * 工具阶段预算：≤max-calls（含 probe）/ ≤max-total-ms / 每次 ≤per-call-ms。
 *
 * <p>超预算时 {@link #acquire()} 返回 false，Dispatcher 直接返回 {@code BUDGET_EXCEEDED}
 * （不执行 SQL）；预算状态按请求创建，不跨请求共享。SQL 超时取
 * {@code min(per-call, remaining-total)}（{@link #callTimeoutMs()}），保证总预算是硬上限。</p>
 */
public final class ToolBudget {

    private final int maxCalls;
    private final long maxTotalMs;
    private final long perCallMs;
    private final long startedAtMs;
    private final LongSupplier clock;
    private int calls;

    public ToolBudget(int maxCalls, long maxTotalMs, long perCallMs) {
        this(maxCalls, maxTotalMs, perCallMs, System::currentTimeMillis);
    }

    /** 供测试注入可控时钟（跨包测试用；生产请用三参构造）。 */
    public ToolBudget(int maxCalls, long maxTotalMs, long perCallMs, LongSupplier clock) {
        this.maxCalls = Math.max(1, maxCalls);
        this.maxTotalMs = Math.max(1L, maxTotalMs);
        this.perCallMs = Math.max(1L, perCallMs);
        this.clock = clock == null ? System::currentTimeMillis : clock;
        this.startedAtMs = this.clock.getAsLong();
    }

    /** 申请一次调用额度（含 probe）。 */
    public synchronized boolean acquire() {
        if (calls >= maxCalls || elapsedMs() >= maxTotalMs) {
            return false;
        }
        calls++;
        return true;
    }

    public synchronized int calls() {
        return calls;
    }

    public long elapsedMs() {
        return Math.max(0L, clock.getAsLong() - startedAtMs);
    }

    public long remainingTotalMs() {
        return Math.max(0L, maxTotalMs - elapsedMs());
    }

    public long perCallMs() {
        return perCallMs;
    }

    public boolean totalExhausted() {
        return elapsedMs() >= maxTotalMs;
    }

    /**
     * 本次调用可用的 SQL 超时：{@code min(per-call, remaining-total)}；剩余≤0 返回 0
     * （调用方直接 {@code BUDGET_EXCEEDED}，不执行 SQL）。
     */
    public long callTimeoutMs() {
        long remaining = remainingTotalMs();
        return remaining <= 0 ? 0L : Math.min(perCallMs, remaining);
    }
}