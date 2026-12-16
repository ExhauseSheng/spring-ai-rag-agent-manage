-- T3：关键操作审计表（用户拍板：审计落库，便于后台查询；本次先覆盖知识库批量删除）
-- 事件语义：一次批量删除写 1 行，target_ids 为本次请求去重后的库 ID 集合。
CREATE TABLE audit_log (
  id BIGINT NOT NULL PRIMARY KEY,                 -- 雪花 ID（MP ASSIGN_ID）
  event_type VARCHAR(64) NOT NULL,                -- 事件类型，如 KB_BATCH_DELETE
  actor_id BIGINT,                                -- 操作人用户 ID
  actor_username VARCHAR(64),                     -- 操作人用户名（冗余快照，用户改名/删除后仍可追溯）
  actor_role VARCHAR(16),                         -- 操作人角色（ADMIN / USER）
  target_type VARCHAR(32) NOT NULL,               -- 目标资源类型，如 KNOWLEDGE_BASE
  target_ids TEXT,                                -- 目标 ID 集合（JSON 数组文本）
  result VARCHAR(16) NOT NULL,                    -- SUCCESS / PARTIAL / FAIL
  deleted_count INT NOT NULL DEFAULT 0,           -- 成功删除条数
  failed_count INT NOT NULL DEFAULT 0,            -- 失败条数
  fail_detail TEXT,                               -- 失败明细（JSON：[{id,code,message}]）
  ip VARCHAR(64),                                 -- 请求来源 IP（getRemoteAddr）
  cost_ms BIGINT,                                 -- 操作耗时（毫秒）
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  KEY idx_audit_actor_time (actor_id, created_at),
  KEY idx_audit_event_time (event_type, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;