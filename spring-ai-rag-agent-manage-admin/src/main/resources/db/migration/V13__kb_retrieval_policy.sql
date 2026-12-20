-- P1.2-S45：按知识库配置检索方式（V13）
-- retrieval_mode : NULL = 跟随全局 app.retrieval.mode（vector/hybrid）
-- rerank_enabled  : NULL = 跟随全局 app.retrieval.rerank.enabled（1=开 0=关）
-- 旧行保持 NULL，行为与 S42 完全一致；预设（doc/table）在写入时展开为显式值，不存预设名。
ALTER TABLE kb_qa_config
  ADD COLUMN retrieval_mode VARCHAR(16) NULL COMMENT 'NULL=跟随全局 app.retrieval.mode；vector/hybrid',
  ADD COLUMN rerank_enabled TINYINT NULL COMMENT 'NULL=跟随全局 app.retrieval.rerank.enabled；1=开 0=关';