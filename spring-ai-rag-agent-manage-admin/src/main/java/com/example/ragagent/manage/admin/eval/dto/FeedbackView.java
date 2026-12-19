package com.example.ragagent.manage.admin.eval.dto;

import java.time.LocalDateTime;

/**
 * 反馈出参（G8c）。id/traceId/userId 为雪花 Long（JSON 字符串）；
 * 计数入参 total/size/current 在分页外层用 int。
 */
public record FeedbackView(Long id, Long traceId, String sessionId, Long userId,
                           String feedbackKey, String clientKey,
                           String rating, String reason, String comment,
                           LocalDateTime createdAt, LocalDateTime updatedAt,
                           String question, String retrievalMode, Integer hitCount,
                           Boolean rerankApplied) {
}