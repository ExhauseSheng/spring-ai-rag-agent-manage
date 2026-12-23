package com.example.ragagent.manage.admin.usage.dto;

import java.math.BigDecimal;

/**
 * 用量报表分组行（day / kb / user）。
 *
 * <p>数值类型刻意不用 Long：全局 Jackson 把 Long/long 序列化成字符串（M2-007/008），
 * 前端会拿到 "12345" 而不是 number。计数用 int、token/耗时用 double；
 * 金额用 BigDecimal（{@code qa_usage.cost_usd DECIMAL(12,8)} 的精确 SUM），
 * JSON 仍以 number 下发，前端统一 {@code toFixed(6)}。</p>
 *
 * @param kbId      知识库分组时=知识库 id（字符串），其余为 null
 * @param userId    用户分组时=用户 id（字符串）；「未知用户」行为 null
 * @param avgLatencyMs 组内加权平均耗时（ms）
 */
public record UsageGroup(String key, String label, String kbId, String userId,
                         int questionCount, double promptTokens, double completionTokens,
                         double cacheHitTokens, BigDecimal costUsd, double avgLatencyMs,
                         int interruptedCount) {
}