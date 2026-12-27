package com.example.ragagent.manage.admin.table.agent;

import java.util.Map;

import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.DefaultToolDefinition;
import org.springframework.ai.tool.definition.ToolDefinition;

import com.example.ragagent.manage.admin.table.tool.ToolDispatcher;
import com.example.ragagent.manage.admin.table.tool.ToolErrorCode;
import com.example.ragagent.manage.admin.table.tool.ToolResult;
import com.example.ragagent.manage.admin.table.tool.ToolSpec;

/**
 * Stage1 工具回调：**schema 来自 {@link ToolSpec} 的规范 JSON**（不做反射生成），执行委托
 * {@link ToolDispatcher}（开关/白名单/预算/审计都在那里）。
 *
 * <p>Stage1 关闭自动工具顾问（{@code TOOL_CALLING_ADVISOR_AUTO_REGISTER=false}），因此
 * 模型返回的 tool_calls 不会被框架执行；本类只负责把 canonical schema 交给模型。
 * {@link #call} 仅在直接调用（调试/测试）时用一次性预算，Stage1 主路径由
 * ToolAgentService 用共享 ToolBudget 执行，不经过框架。</p>
 */
public class CanonicalToolCallback implements ToolCallback {

    private final ToolSpec spec;
    private final ToolDispatcher dispatcher;

    public CanonicalToolCallback(ToolSpec spec, ToolDispatcher dispatcher) {
        this.spec = spec;
        this.dispatcher = dispatcher;
    }

    @Override
    public ToolDefinition getToolDefinition() {
        return DefaultToolDefinition.builder()
                .name(spec.name())
                .description(spec.description())
                .inputSchema(spec.parametersJson())
                .build();
    }

    @Override
    public String call(String toolInput) {
        return call(toolInput, null);
    }

    /**
     * 框架自动执行路径一律拒绝：Stage1 生产路径由 ToolAgentService 手动 dispatch（共享预算）。
     * 这样即便 auto-register 开关失效，框架也拿不到执行入口（变异 M31 未锁定该开关的兜底）。
     */
    @Override
    public String call(String toolInput, ToolContext toolContext) {
        return dispatcher.toJson(spec.name(),
                ToolResult.error(spec.name(), ToolErrorCode.TOOL_NOT_ALLOWED));
    }

    public ToolSpec spec() {
        return spec;
    }
}