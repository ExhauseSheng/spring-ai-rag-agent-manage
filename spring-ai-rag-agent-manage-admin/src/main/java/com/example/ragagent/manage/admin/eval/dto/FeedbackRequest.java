package com.example.ragagent.manage.admin.eval.dto;

/**
 * 提交/更新答案反馈（G8c；登录用户）。
 *
 * @param traceId   关联的 qa_trace id（可空；为空时用 sessionId 归属校验）
 * @param sessionId 会话标识（chat-{uid}-{kbId}）
 * @param clientKey 前端稳定幂等键（无 trace 时必填；格式 m:{sessionId}#{answerHash}）
 * @param rating    UP / DOWN
 * @param reason    可选短原因（≤64），如“答非所问/信息过时/引用不对/其他”
 * @param comment   可选补充（≤500）
 */
public record FeedbackRequest(Long traceId, String sessionId, String clientKey, String rating,
                              String reason, String comment) {
}