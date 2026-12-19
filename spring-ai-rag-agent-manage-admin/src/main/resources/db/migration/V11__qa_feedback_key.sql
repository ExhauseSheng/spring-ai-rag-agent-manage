-- P1.1-S22：反馈幂等键（V11）
-- 背景：V10 的唯一键 (user_id, trace_id) 对 NULL 不去重，且无 trace 时服务端无条件 insert，
-- 同一用户同一会话连点会产生多行。V11 引入稳定 feedback_key：
--   * 有 trace_id  → t:{traceId}
--   * 无 trace_id  → 前端稳定 clientKey（m:{sessionId}#{answerHash}）
-- client_key 单独保存一份：历史消息刷新后没有 traceId，可用它定位“同一答案”的原反馈行，
-- 在保持 canonical feedback_key=t:{traceId} 的同时做到 1 行幂等。
ALTER TABLE qa_feedback ADD COLUMN feedback_key VARCHAR(128) NULL AFTER user_id;
ALTER TABLE qa_feedback ADD COLUMN client_key VARCHAR(128) NULL AFTER feedback_key;

-- 旧数据回填：有 trace 用 t:{traceId}；无 trace 用 legacy:{id}（历史上无 clientKey 可用）
UPDATE qa_feedback
   SET feedback_key = CASE
         WHEN trace_id IS NOT NULL THEN CONCAT('t:', trace_id)
         ELSE CONCAT('legacy:', id)
       END
 WHERE feedback_key IS NULL;

ALTER TABLE qa_feedback MODIFY COLUMN feedback_key VARCHAR(128) NOT NULL;

-- 去掉对 NULL 不去重的旧唯一键，改由 feedback_key 统一执法
ALTER TABLE qa_feedback DROP INDEX uk_qa_feedback_user_trace;
ALTER TABLE qa_feedback ADD UNIQUE KEY uk_qa_feedback_user_key (user_id, feedback_key);
-- 历史消息刷新后用 clientKey 定位原行（非唯一：trace 行与无 trace 行都可能存在同一 clientKey 的一次迁移）
ALTER TABLE qa_feedback ADD KEY idx_qa_feedback_client (user_id, client_key);