package com.example.ragagent.manage.admin.table.tool;

/**
 * 工具执行上下文（服务端注入；**工具参数里绝不出现 kbId/userId**）。
 *
 * @param kbId      当前知识库（必须来自入口鉴权后的会话）
 * @param userId    用户 id（审计用；工具实现不据此放宽权限）
 * @param sessionId 会话 id（可空）
 */
public record ToolContext(Long kbId, Long userId, String sessionId) {
}