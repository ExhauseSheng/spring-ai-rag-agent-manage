package com.example.ragagent.manage.admin.table.tool;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

import com.example.ragagent.manage.admin.recall.RecallService;
import com.example.ragagent.manage.admin.recall.dto.RecallResult;
import com.example.ragagent.manage.admin.table.TableCardRepository;
import com.example.ragagent.manage.admin.table.TableSearchService;

/**
 * S1：search_kb 异步执行必须走专用有界 executor（2/8/Abort），不占 commonPool；
 * 超时不涨线程、队列满立即拒绝、预算 0 不提交、worker 上下文（Security/ToolBudget）还原且并发不串。
 */
class ToolAsyncExecutionTest {

    private final TableToolProperties props = props();
    private final TableToolQueryService query = mock(TableToolQueryService.class);
    private final TableCardRepository repository = mock(TableCardRepository.class);
    private final TableSearchService search = mock(TableSearchService.class);
    private final RecallService recallService = mock(RecallService.class);
    private final ThreadPoolTaskExecutor executor = executor();

    private static TableToolProperties props() {
        TableToolProperties p = new TableToolProperties();
        p.setEnabled(true);
        p.setKbAllowlist(List.of(1L));
        p.setSearchKbEnabled(true);
        p.setPerCallMs(50);
        return p;
    }

    private static ThreadPoolTaskExecutor executor() {
        // 直接用真实 Bean（S1.1：不要自建一份“看起来一样”的池子）
        return new com.example.ragagent.manage.admin.config.AsyncConfig().searchKbExecutor();
    }

    private ToolDispatcher dispatcher() {
        return new ToolDispatcher(props, new ToolRegistry(props), handlers(executor),
                new tools.jackson.databind.ObjectMapper());
    }

    private TableToolHandlers handlers(org.springframework.core.task.AsyncTaskExecutor exec) {
        ResultTruncator truncator = new ResultTruncator(props, new tools.jackson.databind
                .ObjectMapper());
        return new TableToolHandlers(query, repository,
                new TableDiscoveryService(search, repository), truncator, props, recallService,
                exec);
    }

    @AfterEach
    void cleanup() {
        SecurityContextHolder.clearContext();
        ToolBudgetContext.clear();
        executor.shutdown();
    }

    private static ToolResult call(ToolDispatcher dispatcher, ToolContext ctx) {
        return dispatcher.execute(ToolRegistry.SEARCH_KB, ToolArgs.map("query", "q"), ctx);
    }

    @Test
    void slowRecallNeverGrowsWorkerCount() throws Exception {
        when(recallService.recallForTool(anyLong(), anyString(), anyInt(), anyDouble()))
                .thenAnswer(invocation -> {
                    Thread.sleep(300);   // 阻塞调用：cancel 不会中断
                    return new RecallResult(0, 0.0, List.of(), "q");
                });
        ToolDispatcher dispatcher = dispatcher();
        for (int i = 0; i < 4; i++) {
            ToolResult result = call(dispatcher, new ToolContext(1L, 1L, "s" + i));
            assertThat(result.errorCode()).isEqualTo(ToolErrorCode.TIMEOUT);
            Thread.sleep(80);
            assertThat(executor.getPoolSize()).isLessThanOrEqualTo(2);
            assertThat(executor.getActiveCount()).isLessThanOrEqualTo(2);
        }
        Thread.sleep(400);
        assertThat(executor.getPoolSize()).isLessThanOrEqualTo(2);
    }

    @Test
    void saturatedQueueRejectsImmediatelyWithoutInvokingRecall() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        List<Future<?>> blockers = new ArrayList<>();
        for (int i = 0; i < 10; i++) {   // 2 workers + 8 queue
            blockers.add(executor.submit(() -> {
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }));
        }
        ToolDispatcher dispatcher = dispatcher();
        long startedAt = System.currentTimeMillis();
        ToolResult result = call(dispatcher, new ToolContext(1L, 1L, "s1"));
        long elapsed = System.currentTimeMillis() - startedAt;

        assertThat(result.errorCode()).isEqualTo(ToolErrorCode.BUDGET_EXCEEDED);
        assertThat(elapsed).isLessThan(500);
        verify(recallService, never()).recallForTool(anyLong(), anyString(), anyInt(),
                anyDouble());
        release.countDown();
        for (Future<?> blocker : blockers) {
            blocker.get(2, TimeUnit.SECONDS);
        }
    }

    @Test
    void exhaustedBudgetDoesNotSubmitTask() {
        long[] now = {0L};
        ToolBudget budget = new ToolBudget(4, 100L, 50L, () -> now[0]);
        now[0] = 100L;   // remaining=0
        org.springframework.core.task.AsyncTaskExecutor countingExecutor =
                mock(org.springframework.core.task.AsyncTaskExecutor.class);
        TableToolHandlers handlers = handlers(countingExecutor);

        // 直接进 handler（绕过 Dispatcher precheck），证明预算 0 时 worker 一次都不提交
        assertThatThrownBy(() -> ToolBudgetContext.runWith(budget,
                () -> handlers.searchKb(ToolArgs.map("query", "q"),
                        new ToolContext(1L, 1L, "s1"))))
                .isInstanceOf(ToolValidationException.class)
                .extracting(e -> ((ToolValidationException) e).code())
                .isEqualTo(ToolErrorCode.BUDGET_EXCEEDED);
        verify(countingExecutor, never()).submit(org.mockito.ArgumentMatchers.any(
                java.util.concurrent.Callable.class));
        verify(recallService, never()).recallForTool(anyLong(), anyString(), anyInt(),
                anyDouble());
    }

    @Test
    void workerContextIsRestoredAfterCall() throws Exception {
        SecurityContextHolder.getContext().setAuthentication(new TestingAuthenticationToken(
                1L, "n/a", List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));
        AtomicReference<String> workerAuth = new AtomicReference<>();
        when(recallService.recallForTool(anyLong(), anyString(), anyInt(), anyDouble()))
                .thenAnswer(invocation -> {
                    workerAuth.set(String.valueOf(SecurityContextHolder.getContext()
                            .getAuthentication().getAuthorities().iterator().next()));
                    // worker 内必须看得到当前请求的预算（非 null），否则上下文传播形同虚设
                    if (ToolBudgetContext.currentBudget() == null) {
                        workerAuth.set("no-budget");
                    }
                    return new RecallResult(0, 0.0, List.of(), "q");
                });

        assertThat(call(dispatcher(), new ToolContext(1L, 1L, "s1")).ok()).isTrue();
        assertThat(workerAuth.get()).isEqualTo("ROLE_ADMIN");

        // 复用同一 worker 线程：上下文必须已被 finally 还原为空
        AtomicReference<Object> leakedAuth = new AtomicReference<>("unset");
        AtomicReference<Object> leakedBudget = new AtomicReference<>("unset");
        executor.submit(() -> {
            leakedAuth.set(SecurityContextHolder.getContext().getAuthentication());
            leakedBudget.set(ToolBudgetContext.currentBudget());
        }).get(2, TimeUnit.SECONDS);
        assertThat(leakedAuth.get()).isNull();
        assertThat(leakedBudget.get()).isNull();
    }

    @Test
    void runWithRestoresWorkerBudgetOnSameThread() throws Exception {
        ToolBudget budget = new ToolBudget(4, 8_000, 1_500);
        AtomicReference<Object> afterRun = new AtomicReference<>("unset");
        AtomicReference<Object> insideRun = new AtomicReference<>("unset");
        executor.submit(() -> {
            ToolBudgetContext.runWith(budget, () -> {
                insideRun.set(ToolBudgetContext.currentBudget());
                return null;
            });
            afterRun.set(ToolBudgetContext.currentBudget());
        }).get(2, TimeUnit.SECONDS);

        assertThat(insideRun.get()).isSameAs(budget);
        assertThat(afterRun.get()).isNull();   // finally 必须还原，不能把预算留在线程里

        // 嵌套 runWith：内层结束必须恢复外层预算，而不是置空
        ToolBudget outer = new ToolBudget(4, 8_000, 1_500);
        ToolBudget inner = new ToolBudget(4, 8_000, 1_500);
        AtomicReference<Object> afterInner = new AtomicReference<>("unset");
        executor.submit(() -> ToolBudgetContext.runWith(outer, () -> {
            ToolBudgetContext.runWith(inner, () -> null);
            afterInner.set(ToolBudgetContext.currentBudget());
            return null;
        })).get(2, TimeUnit.SECONDS);
        assertThat(afterInner.get()).isSameAs(outer);
    }

    @Test
    void concurrentRequestsKeepTheirOwnSecurityContext() throws Exception {
        props.setPerCallMs(2_000);   // 慢召回 80ms < 本用例超时，验证两条请求都成功且不串上下文
        java.util.Set<String> seen = java.util.Collections.synchronizedSet(
                new java.util.LinkedHashSet<>());
        when(recallService.recallForTool(anyLong(), anyString(), anyInt(), anyDouble()))
                .thenAnswer(invocation -> {
                    var auth = SecurityContextHolder.getContext().getAuthentication();
                    String principal = auth == null ? "null" : String.valueOf(auth.getPrincipal());
                    seen.add(principal);
                    Thread.sleep(80);
                    return new RecallResult(0, 0.0, List.of(), principal);
                });
        ToolDispatcher dispatcher = dispatcher();
        ExecutorService callers = Executors.newFixedThreadPool(2);
        try {
            Future<Boolean> admin = callers.submit(() -> {
                SecurityContextHolder.getContext().setAuthentication(
                        new TestingAuthenticationToken(1L, "n/a",
                                List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));
                try {
                    return call(dispatcher, new ToolContext(1L, 1L, "a")).ok();
                } finally {
                    SecurityContextHolder.clearContext();
                }
            });
            Future<Boolean> user = callers.submit(() -> {
                SecurityContextHolder.getContext().setAuthentication(
                        new TestingAuthenticationToken(7L, "n/a",
                                List.of(new SimpleGrantedAuthority("ROLE_USER"))));
                try {
                    return call(dispatcher, new ToolContext(1L, 7L, "u")).ok();
                } finally {
                    SecurityContextHolder.clearContext();
                }
            });
            assertThat(admin.get(3, TimeUnit.SECONDS)).isTrue();
            assertThat(user.get(3, TimeUnit.SECONDS)).isTrue();
            assertThat(seen).containsExactlyInAnyOrder("1", "7");
        } finally {
            callers.shutdownNow();
        }
    }
}