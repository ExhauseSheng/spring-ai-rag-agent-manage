-- M3：分段向量化状态标记（技术报告 §3.6；排期 M3 #1 向量化）
-- embedded: 0 = 未向量化（新插入默认值 / 向量写入失败待补刷），1 = 已写入 Milvus
-- 置 1 时机：解析成功批量向量化后、人工新增/编辑单分段向量化成功后。
-- 补刷时机：应用启动时对 embedded=0 且所属文档为 SUCCESS 的分段自动补刷
-- （覆盖 M2 存量分段，以及 Ollama 停机期间写入失败的分段——恢复后重启即自愈）。
ALTER TABLE document_chunk
  ADD COLUMN embedded TINYINT NOT NULL DEFAULT 0,
  ADD KEY idx_chunk_embedded (embedded);
