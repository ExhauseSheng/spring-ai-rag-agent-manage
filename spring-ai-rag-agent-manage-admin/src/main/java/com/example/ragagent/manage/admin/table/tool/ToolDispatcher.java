package com.example.ragagent.manage.admin.table.tool;

import java.security.MessageDigest;
import java.sql.SQLTimeoutException;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.stereotype.Component;

import com.example.ragagent.manage.admin.common.LogSafe;

import tools.jackson.databind.ObjectMapper;

/**
 * 工具调度器（设计 §3.1/§3.3/§3.4）：开关 → kb 白名单 → 注册白名单 → 预算 → 执行 → 审计。
 *
 * <p><b>审计日志只含</b> toolName/argsHash/rows/cells/bytes/truncated/errorCode/elapsedMs；
 * 绝不记参数值、结果值、SQL、表内容。未知工具名不落原文（模型可传任意字符串）。</p>
 *
 * <p>预算对象按请求创建（{@link #newBudget()}），不跨请求共享。</p>
 */
@Component
public class ToolDispatcher {

    private static final Logger log = LoggerFactory.getLogger(ToolDispatcher.class);

    private final TableToolProperties props;
    private final ToolRegistry registry;
    private final TableToolHandlers handlers;
    private final ObjectMapper objectMapper;

    public ToolDispatcher(TableToolProperties props, ToolRegistry registry,
                          TableToolHandlers handlers, ObjectMapper objectMapper) {
        this.props = props;
        this.registry = registry;
        this.handlers = handlers;
        this.objectMapper = objectMapper;
    }

    /** 一次工具阶段（含 probe）共用的预算。 */
    public ToolBudget newBudget() {
        return new ToolBudget(props.getMaxCalls(), props.getMaxTotalMs(), props.getPerCallMs());
    }

    /**
     * 单次调用（自建一次性预算）。
     *
     * <p><b>仅供单测/直调</b>：B5 的 Stage1 必须用 {@link #execute(String, Map, ToolContext, ToolBudget)}
     * 在一轮工具阶段内共享同一个 {@link ToolBudget}，否则 max-calls 会被逐次重置。</p>
     */
    public ToolResult execute(String toolName, Map<String, Object> args, ToolContext ctx) {
        return execute(toolName, args, ctx, newBudget());
    }

    public ToolResult execute(String toolName, Map<String, Object> args, ToolContext ctx,
                              ToolBudget budget) {
        if (!props.isEnabled()) {
            return reject(toolName, ToolErrorCode.TOOL_DISABLED);
        }
        if (ctx == null || !props.allowsKb(ctx.kbId())) {
            auditReject(toolName, args, ToolErrorCode.KB_NOT_ALLOWED);
            return reject(toolName, ToolErrorCode.KB_NOT_ALLOWED);
        }
        if (!registry.isRegistered(toolName)) {
            auditReject(toolName, args, ToolErrorCode.TOOL_NOT_ALLOWED);
            return reject(toolName, ToolErrorCode.TOOL_NOT_ALLOWED);
        }
        TableToolHandlers.ToolHandler handler = handlers.handler(toolName);
        if (handler == null) {
            auditReject(toolName, args, ToolErrorCode.TOOL_NOT_ALLOWED);
            return reject(toolName, ToolErrorCode.TOOL_NOT_ALLOWED);
        }
        if (budget == null || !budget.acquire()) {
            auditReject(toolName, args, ToolErrorCode.BUDGET_EXCEEDED);
            return reject(toolName, ToolErrorCode.BUDGET_EXCEEDED);
        }
        if (budget.callTimeoutMs() <= 0) {
            auditReject(toolName, args, ToolErrorCode.BUDGET_EXCEEDED);
            return reject(toolName, ToolErrorCode.BUDGET_EXCEEDED);
        }
        long startedAt = System.nanoTime();
        // P1-2：save/restore（不能 clear）——外层（ToolAgentService gate）已发布同一预算，
        // 内层 clear 会把外层预算抹掉，分类器/后续调用读到 null。
        ToolBudget previousBudget = ToolBudgetContext.currentBudget();
        ToolBudgetContext.set(budget);
        try {
            ToolResult result = handler.handle(args == null ? Map.of() : args, ctx);
            long elapsedMs = elapsedMs(startedAt);
            ToolResult withElapsed = new ToolResult(result.tool(), result.ok(), result.data(),
                    result.meta().withElapsed(elapsedMs), result.errorCode(), result.message());
            auditSuccess(toolName, args, withElapsed, elapsedMs);
            return withElapsed;
        } catch (ToolValidationException e) {
            long elapsedMs = elapsedMs(startedAt);
            auditError(toolName, args, e.code(), elapsedMs, null);
            return ToolResult.error(toolName, e.code(), e.getMessage());
        } catch (RuntimeException e) {
            long elapsedMs = elapsedMs(startedAt);
            ToolErrorCode code = isTimeout(e) ? ToolErrorCode.TIMEOUT : ToolErrorCode.INTERNAL;
            auditError(toolName, args, code, elapsedMs, e);
            return ToolResult.error(toolName, code);
        } finally {
            if (previousBudget == null) {
                ToolBudgetContext.clear();
            } else {
                ToolBudgetContext.set(previousBudget);
            }
        }
    }

    /** Spring 的 QueryTimeoutException 或 JDBC 的 SQLTimeoutException（含包装链）都算超时。 */
    static boolean isTimeout(Throwable failure) {
        Throwable current = failure;
        for (int depth = 0; current != null && depth < 8; depth++) {
            if (current instanceof QueryTimeoutException
                    || current instanceof SQLTimeoutException) {
                return true;
            }
            if (current.getCause() == current) {
                break;
            }
            current = current.getCause();
        }
        return false;
    }

    /** 参数哈希（SHA-256）：键排序后序列化，避免同义 map 顺序不同导致 hash 抖动。 */
    String argsHash(Map<String, Object> args) {
        try {
            byte[] json = objectMapper.writeValueAsBytes(canonical(args == null ? Map.of() : args));
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(json));
        } catch (Exception e) {
            return "unavailable";
        }
    }

    private static Object canonical(Object value) {
        if (value instanceof Map<?, ?> map) {
            TreeMap<String, Object> sorted = new TreeMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                sorted.put(String.valueOf(entry.getKey()), canonical(entry.getValue()));
            }
            return sorted;
        }
        if (value instanceof List<?> list) {
            return list.stream().map(ToolDispatcher::canonical).toList();
        }
        return value;
    }

    private static long elapsedMs(long startedAt) {
        return Math.max(0L, (System.nanoTime() - startedAt) / 1_000_000L);
    }

    private ToolResult reject(String toolName, ToolErrorCode code) {
        String safeName = registry.isRegistered(toolName) ? toolName : "unknown";
        log.warn("event=tool_call toolName={} errorCode={} stage=precheck", safeName, code.name());
        return ToolResult.error(toolName, code);
    }

    private void auditReject(String toolName, Map<String, Object> args, ToolErrorCode code) {
        log.warn("event=tool_call toolName={} argsHash={} errorCode={}",
                registry.isRegistered(toolName) ? toolName : "unknown", argsHash(args),
                code.name());
    }

    private void auditSuccess(String toolName, Map<String, Object> args, ToolResult result,
                              long elapsedMs) {
        ToolResult.Meta meta = result.meta();
        log.info("event=tool_call toolName={} argsHash={} rows={} cells={} bytes={}"
                        + " truncated={} errorCode={} elapsedMs={}",
                toolName, argsHash(args), meta.rows(), meta.cells(), meta.bytes(),
                meta.truncated(), result.ok() ? "none" : codeName(result), elapsedMs);
    }

    private void auditError(String toolName, Map<String, Object> args, ToolErrorCode code,
                            long elapsedMs, Throwable failure) {
        if (failure == null) {
            log.warn("event=tool_call toolName={} argsHash={} errorCode={} elapsedMs={}",
                    toolName, argsHash(args), code.name(), elapsedMs);
            return;
        }
        log.warn("event=tool_call toolName={} argsHash={} errorCode={} elapsedMs={} reason={}",
                toolName, argsHash(args), code.name(), elapsedMs,
                LogSafe.reason(LogSafe.TOOL_CALL_FAILED, failure));
    }

    private static String codeName(ToolResult result) {
        return result.errorCode() == null ? "none" : result.errorCode().name();
    }

    /**
     * 结果转 JSON 字符串（Stage1 的 tool 返回值 / 日志外发）。
     *
     * <p>只序列化数据，不做额外加工；解析失败/序列化失败给稳定错误对象。</p>
     */
    public String toJson(String toolName, ToolResult result) {
        try {
            return objectMapper.writeValueAsString(result.toMap());
        } catch (Exception e) {
            return "{\"tool\":\"" + (registry.isRegistered(toolName) ? toolName : "unknown")
                    + "\",\"ok\":false,\"errorCode\":\"INTERNAL\",\"message\":\"内部错误\"}";
        }
    }

    /** 供测试：可复算的稳定参数哈希。 */
    public static String hashOf(Map<String, Object> args, ObjectMapper mapper) {
        try {
            byte[] json = mapper.writeValueAsBytes(canonical(args == null ? Map.of() : args));
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(json));
        } catch (Exception e) {
            return "unavailable";
        }
    }
}