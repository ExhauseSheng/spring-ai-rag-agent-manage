package com.example.ragagent.manage.admin.table.tool;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

import com.example.ragagent.manage.admin.common.BizException;
import com.example.ragagent.manage.admin.recall.RecallService;
import com.example.ragagent.manage.admin.recall.dto.RecallResult;
import com.example.ragagent.manage.admin.table.TableCardRepository;
import com.example.ragagent.manage.admin.table.TableSearchService;

/**
 * B6 P1：search_kb 异步线程必须带上调用方 SecurityContext（否则真实 RecallService requireVisible=403），
 * 且 403 要映射为 KB_NOT_ALLOWED，不许吞成 INTERNAL。
 */
class SearchKbSecurityContextTest {

    private final TableToolProperties props = props();
    private final TableToolQueryService query = mock(TableToolQueryService.class);
    private final TableCardRepository repository = mock(TableCardRepository.class);
    private final TableSearchService search = mock(TableSearchService.class);
    private final RecallService recallService = mock(RecallService.class);
    private final AtomicReference<String> seenAuthority = new AtomicReference<>();

    private static final java.util.concurrent.ExecutorService SEARCH_KB_POOL =
            java.util.concurrent.Executors.newFixedThreadPool(2);
    private static final org.springframework.core.task.AsyncTaskExecutor SEARCH_KB_EXECUTOR =
            new org.springframework.core.task.support.TaskExecutorAdapter(SEARCH_KB_POOL);

    @org.junit.jupiter.api.AfterAll
    static void shutdownPool() {
        SEARCH_KB_POOL.shutdownNow();
    }

    private ToolDispatcher dispatcher() {
        ResultTruncator truncator = new ResultTruncator(props, new tools.jackson.databind
                .ObjectMapper());
        TableToolHandlers handlers = new TableToolHandlers(query, repository,
                new TableDiscoveryService(search, repository), truncator, props, recallService,
                SEARCH_KB_EXECUTOR);
        return new ToolDispatcher(props, new ToolRegistry(props), handlers,
                new tools.jackson.databind.ObjectMapper());
    }

    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
    }

    private static TableToolProperties props() {
        TableToolProperties properties = new TableToolProperties();
        properties.setEnabled(true);
        properties.setKbAllowlist(List.of(1L));
        properties.setSearchKbEnabled(true);
        return properties;
    }

    private void login(Long uid, String authority) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(uid, "n/a",
                        List.of(new SimpleGrantedAuthority(authority))));
    }

    @Test
    void adminContextPropagatesIntoAsyncToolThread() {
        login(1L, "ROLE_ADMIN");
        when(recallService.recallForTool(anyLong(), anyString(), anyInt(), anyDouble()))
                .thenAnswer(invocation -> {
                    var auth = SecurityContextHolder.getContext().getAuthentication();
                    seenAuthority.set(auth == null ? "null"
                            : auth.getAuthorities().iterator().next().getAuthority());
                    return new RecallResult(0, 0.0, List.of(new RecallResult.Hit(1, 0.9,
                            9L, "a.md", 1, 11L, "内容")), "q");
                });

        ToolResult result = dispatcher().execute(ToolRegistry.SEARCH_KB,
                ToolArgs.map("query", "q"), new ToolContext(1L, 1L, "s1"));

        assertThat(result.ok()).isTrue();
        assertThat(seenAuthority.get()).isEqualTo("ROLE_ADMIN");
    }

    @Test
    void authorizedUserContextPropagates() {
        login(7L, "ROLE_USER");
        when(recallService.recallForTool(anyLong(), anyString(), anyInt(), anyDouble()))
                .thenAnswer(invocation -> {
                    var auth = SecurityContextHolder.getContext().getAuthentication();
                    seenAuthority.set(auth == null ? "null" : String.valueOf(auth.getPrincipal()));
                    return new RecallResult(0, 0.0, List.of(), "q");
                });

        ToolResult result = dispatcher().execute(ToolRegistry.SEARCH_KB,
                ToolArgs.map("query", "q"), new ToolContext(1L, 7L, "s1"));

        assertThat(result.ok()).isTrue();
        assertThat(seenAuthority.get()).isEqualTo("7");
    }

    @Test
    void noPermissionMapsToKbNotAllowedNotInternal() {
        when(recallService.recallForTool(anyLong(), anyString(), anyInt(), anyDouble()))
                .thenThrow(new BizException(403, "无权限"));

        ToolResult result = dispatcher().execute(ToolRegistry.SEARCH_KB,
                ToolArgs.map("query", "q"), new ToolContext(1L, 7L, "s1"));

        assertThat(result.errorCode()).isEqualTo(ToolErrorCode.KB_NOT_ALLOWED);
        assertThat(result.message()).doesNotContain("无权限");
    }

    @Test
    void unauthorized401AlsoMapsToKbNotAllowed() {
        when(recallService.recallForTool(anyLong(), anyString(), anyInt(), anyDouble()))
                .thenThrow(new BizException(401, "未登录"));

        ToolResult result = dispatcher().execute(ToolRegistry.SEARCH_KB,
                ToolArgs.map("query", "q"), new ToolContext(1L, 7L, "s1"));

        assertThat(result.errorCode()).isEqualTo(ToolErrorCode.KB_NOT_ALLOWED);
    }

    @Test
    void anonymousThreadAlsoSeesCallerContextNotLeak() {
        // 无登录：异步内必须是空认证（RecallService 会 403），且执行后当前线程上下文仍为空
        when(recallService.recallForTool(anyLong(), anyString(), anyInt(), anyDouble()))
                .thenAnswer(invocation -> {
                    var auth = SecurityContextHolder.getContext().getAuthentication();
                    seenAuthority.set(auth == null ? "null" : "leak");
                    throw new BizException(403, "无权限");
                });

        ToolResult result = dispatcher().execute(ToolRegistry.SEARCH_KB,
                ToolArgs.map("query", "q"), new ToolContext(1L, null, "s1"));

        assertThat(result.errorCode()).isEqualTo(ToolErrorCode.KB_NOT_ALLOWED);
        assertThat(seenAuthority.get()).isEqualTo("null");
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
    }
}