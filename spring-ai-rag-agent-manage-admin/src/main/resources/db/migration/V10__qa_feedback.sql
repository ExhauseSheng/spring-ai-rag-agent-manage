-- P1.1 G8c：答案反馈/标注（V10）
-- 一条反馈 = 某用户对某次问答答案（qa_trace）的评价；trace 可空（关联不上时仍允许提交）。
-- 同一用户对同一 trace 只保留一行（service 更新 + 唯一键兜底；MySQL 唯一键中 NULL 可重复，
-- 故 trace_id 为空时天然允许多条）。
CREATE TABLE qa_feedback (
  id BIGINT NOT NULL PRIMARY KEY,                 -- 雪花 ID（MP ASSIGN_ID）
  trace_id BIGINT,                                -- 关联 qa_trace.id（可空）
  session_id VARCHAR(255),                        -- 会话标识（chat-{uid}-{kbId}；可空）
  user_id BIGINT NOT NULL,                        -- 提交人
  rating VARCHAR(8) NOT NULL,                     -- UP / DOWN
  reason VARCHAR(64),                             -- 短枚举/短文本：答非所问/信息过时/引用不对/其他
  comment VARCHAR(500),                           -- 可选补充说明（限长，避免 TEXT 65KB 风险）
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  UNIQUE KEY uk_qa_feedback_user_trace (user_id, trace_id),
  KEY idx_qa_feedback_time (created_at, id),
  KEY idx_qa_feedback_trace (trace_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;