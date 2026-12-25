-- B1（P1.2-B）：知识库级 Query 改写开关（V15）
-- 三态语义与 V13 的 retrieval_mode / rerank_enabled 严格一致：
--   NULL = 跟随全局 app.retrieval.query-rewrite.enabled
--   1    = 强制开启（即使全局关闭）
--   0    = 强制关闭（即使全局开启）
-- 旧行保持 NULL，行为与 B1 之前完全一致（全局配置决定）。
ALTER TABLE kb_qa_config
  ADD COLUMN query_rewrite_enabled TINYINT NULL DEFAULT NULL
  COMMENT 'NULL=跟随全局 app.retrieval.query-rewrite.enabled；1=强制开 0=强制关';