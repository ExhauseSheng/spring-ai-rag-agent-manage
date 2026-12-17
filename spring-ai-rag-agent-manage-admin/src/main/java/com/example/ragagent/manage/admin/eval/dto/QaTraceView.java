package com.example.ragagent.manage.admin.eval.dto;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import com.example.ragagent.manage.admin.eval.entity.QaTrace;

/**
 * trace 出参（G11a）。count 字段一律 int（全局 Jackson 把 Long 序列化为字符串）。
 * id/kbId/userId/usageId 等雪花 Long 仍以字符串下发。
 */
public record QaTraceView(
        Long id,
        String sessionId,
        Long kbId,
        Long userId,
        String question,
        String effectiveQuery,
        String retrievalMode,
        boolean rerankApplied,
        int hitCount,
        Double top1Score,
        int recallMs,
        int rerankMs,
        Long usageId,
        LocalDateTime createdAt,
        List<Map<String, Object>> hits) {

    /** 列表行（不含 hits 明细，避免列表过大）。 */
    public static QaTraceView summary(QaTrace row) {
        return base(row, null);
    }

    /** 详情（含 hits）。 */
    public static QaTraceView detail(QaTrace row, List<Map<String, Object>> hits) {
        return base(row, hits);
    }

    private static QaTraceView base(QaTrace row, List<Map<String, Object>> hits) {
        return new QaTraceView(
                row.getId(), row.getSessionId(), row.getKbId(), row.getUserId(),
                row.getQuestion(), row.getEffectiveQuery(), row.getRetrievalMode(),
                row.getRerankApplied() != null && row.getRerankApplied() == 1,
                row.getHitCount() == null ? 0 : row.getHitCount(),
                row.getTop1Score(),
                row.getRecallMs() == null ? 0 : row.getRecallMs(),
                row.getRerankMs() == null ? 0 : row.getRerankMs(),
                row.getUsageId(), row.getCreatedAt(), hits);
    }
}