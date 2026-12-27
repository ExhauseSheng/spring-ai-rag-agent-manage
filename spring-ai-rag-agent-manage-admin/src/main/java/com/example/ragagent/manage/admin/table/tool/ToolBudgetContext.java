package com.example.ragagent.manage.admin.table.tool;

/**
 * 当前线程正在执行的工具预算（Dispatcher 进入 handler 前 set、结束后 clear）。
 *
 * <p>查询层据此把单次 SQL 超时压到 {@code min(per-call, remaining-total)}，并在剩余预算耗尽时
 * 直接拒绝执行（{@code BUDGET_EXCEEDED}），保证 8s 总预算是硬上限。工具为顺序执行，线程模型安全。</p>
 */
public final class ToolBudgetContext {

    private static final ThreadLocal<ToolBudget> CURRENT = new ThreadLocal<>();

    private ToolBudgetContext() {
    }

    static void set(ToolBudget budget) {
        CURRENT.set(budget);
    }

    static void clear() {
        CURRENT.remove();
    }

    /** 当前预算（无 → null）。 */
    static ToolBudget current() {
        return CURRENT.get();
    }

    /** 本次调用可用的 SQL 超时毫秒；无预算时回退 perCall。 */
    public static long callTimeoutMs(long fallbackPerCallMs) {
        ToolBudget budget = CURRENT.get();
        return budget == null ? Math.max(1L, fallbackPerCallMs) : budget.callTimeoutMs();
    }
}