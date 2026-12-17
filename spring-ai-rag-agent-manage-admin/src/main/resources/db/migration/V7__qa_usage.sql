-- P1.1 G11b：问答 token 用量与成本记录（按用户/知识库/时间可聚合）
-- 一次 LLM 问答写 1 行；拒答（未调用模型）不写行；中断/失败时 partial=1（按已收到的部分记录，缺失字段为估算或缺省 0）。
CREATE TABLE qa_usage (
  id BIGINT NOT NULL PRIMARY KEY,                 -- 雪花 ID（MP ASSIGN_ID）
  kb_id BIGINT NOT NULL,
  session_id VARCHAR(255),
  user_id BIGINT,
  model VARCHAR(64) NOT NULL,                     -- 实际模型名（DeepSeek 返回 deepseek-flash 等；本地 Ollama 为 qwen3:8b）
  prompt_tokens INT NOT NULL DEFAULT 0,
  completion_tokens INT NOT NULL DEFAULT 0,
  total_tokens INT NOT NULL DEFAULT 0,
  cache_read_tokens INT NOT NULL DEFAULT 0,       -- DeepSeek prompt_cache_hit_tokens / cached_tokens
  cache_write_tokens INT NOT NULL DEFAULT 0,
  cost_usd DECIMAL(12,8) NOT NULL DEFAULT 0,      -- 按 hit/miss/output 分档计价；本地模型为 0
  pricing_phase VARCHAR(16) NOT NULL,             -- PEAK / OFFPEAK（UTC 周一-周五 01:00-04:00、06:00-10:00 为 PEAK）
  latency_ms BIGINT NOT NULL DEFAULT 0,           -- 从请求开始到流结束/中断的耗时
  partial TINYINT NOT NULL DEFAULT 0,             -- 1 = 流中断/失败时按已收到部分记录（含估算）
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  KEY idx_qa_usage_user_time (user_id, created_at),
  KEY idx_qa_usage_kb_time (kb_id, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;