package com.example.ragagent.manage.admin.knowledge.dto;

/**
 * 问答配置出参（功能设计 4.5 五项 + 恢复默认所需的默认模板）。
 *
 * @param systemPrompt        系统提示词（无配置行时返回内置默认模板——前端预填）
 * @param topN                召回条数 1~20
 * @param threshold           相似度阈值 0~1（两位小数）
 * @param citationEnabled     引用溯源开关（管理员可关）
 * @param refusalEnabled      拒答开关（P0 强制开，恒 true，前端置灰）
 * @param defaultSystemPrompt 默认提示词模板（"恢复默认"按钮数据源，前端不硬编码防漂移）
 */
public record QaConfigView(String systemPrompt, int topN, double threshold,
                           boolean citationEnabled, boolean refusalEnabled,
                           String defaultSystemPrompt) {
}
