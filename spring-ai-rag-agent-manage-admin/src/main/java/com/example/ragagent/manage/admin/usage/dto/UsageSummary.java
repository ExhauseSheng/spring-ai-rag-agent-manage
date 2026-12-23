package com.example.ragagent.manage.admin.usage.dto;

import java.math.BigDecimal;
import java.util.List;

/**
 * 用量与成本报表（`GET /api/admin/usage/summary`）。
 *
 * <p><b>合计口径</b>：所有 totals 字段由同一条 SQL 聚合（与分组同一 WHERE、同一只读事务快照），
 * 前端合计行只允许展示这些值，<b>禁止把分组行相加</b>（四舍五入后会与 totals 差几分）。</p>
 *
 * <p><b>partial 口径</b>：{@code interruptedCount = SUM(partial)}；partial=1 的行其 token 与
 * 花费<b>仍计入</b> totals 与分组（中断不是免费）。</p>
 *
 * <p><b>金额</b>：仅 USD；`SUM(cost_usd)`，不含 OCR / embedding 本地算力。</p>
 */
public record UsageSummary(int questionCount, double promptTokens, double completionTokens,
                           double cacheHitTokens, BigDecimal costUsd, double avgLatencyMs,
                           int interruptedCount, boolean truncated, int groupCount,
                           List<UsageGroup> groups) {
}