package com.example.ragagent.manage.admin.table.tool;

/**
 * 当前线程正在执行的工具预算（Dispatcher/Stage1 入口发布，handler/worker 读取）。
 *
 * <p>查询层据此把单次 SQL 超时压到 {@code min(per-call, remaining-total)}，并在剩余预算耗尽时
 * 直接拒绝执行（{@code BUDGET_EXCEEDED}），保证 8s 总预算是硬上限。</p>
 *
 * <p>线程模型：Dispatcher 与 Stage1 用 save/restore（{@link #runWith}）发布预算，内层结束恢复外层
 * 而非清空；异步 worker（search_kb/意图分类器）也必须 {@code runWith} 并在 finally 还原，
 * 否则上一任务的预算会留在线程里。{@code set/clear} 保持包内，仅供同包测试/Dispatcher 使用。</p>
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

    /** 当前预算（无 → null）；worker 传播用（set 仍保持包内）。 */
    public static ToolBudget currentBudget() {
        return CURRENT.get();
    }

    /** 有预算时返回其 callTimeoutMs；无预算返回 null（供异步 worker 决定是否限流）。 */
    public static Long callTimeoutMsOrNull() {
        ToolBudget budget = CURRENT.get();
        return budget == null ? null : budget.callTimeoutMs();
    }

    /**
     * 在指定预算下执行（worker 用）：set 当前预算，finally 还原 worker 原值（含 null），
     * 避免上一任务的预算留在线程里。异常原样抛出。
     */
    public static <T> T runWith(ToolBudget budget, java.util.concurrent.Callable<T> action) {
        ToolBudget previous = CURRENT.get();
        CURRENT.set(budget);
        try {
            return action.call();
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException(e);
        } finally {
            if (previous == null) {
                CURRENT.remove();
            } else {
                CURRENT.set(previous);
            }
        }
    }
}