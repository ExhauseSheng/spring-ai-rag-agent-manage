-- P1.1-S26：恢复同一用户同一 trace 的数据库级唯一性（V12）
-- 背景：V10 的唯一键 (user_id, trace_id) 因 NULL 不去重被 V11 移除；无 trace 由
-- feedback_key 负责幂等，带 trace 需要 DB 级守门，防止换 clientKey/并发产生 2 行。
--
-- 先清洗历史脏数据：同一 (user_id, trace_id) 多行时保留 id 最大（最新）一行。
-- 用自连接 DELETE，MySQL 安全（不使用同表子查询更新）。
DELETE f FROM qa_feedback f
JOIN qa_feedback keep
  ON keep.user_id = f.user_id
 AND keep.trace_id = f.trace_id
 AND keep.id > f.id
WHERE f.trace_id IS NOT NULL;

-- 说明：旧行 feedback_key 若为 m:/legacy 不做迁移期改写（避免与唯一键冲突）；
-- 服务端 findByTraceId 会按 trace_id 命中，并在下次提交时归一为 t:{traceId}。
-- NULL 在 MySQL 唯一键中允许多行，正合“无 trace 允许多条、由 feedback_key 幂等”的语义。
ALTER TABLE qa_feedback ADD UNIQUE KEY uk_qa_feedback_user_trace (user_id, trace_id);