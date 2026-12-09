-- M2：文档 + 分段 表结构（技术报告 §3.2 业务表；功能设计 4.2/4.3）

-- 文档表：上传原始文件的元数据 + 解析状态机 + 文档级分段策略（重新解析沿用，见功能设计 4.2）
CREATE TABLE document (
  id BIGINT NOT NULL PRIMARY KEY,
  kb_id BIGINT NOT NULL,
  filename VARCHAR(255) NOT NULL,          -- 原始文件名（允许重名，视为新文档）
  ext VARCHAR(16) NOT NULL,                -- 小写扩展名，如 pdf/docx/txt
  size_bytes BIGINT NOT NULL,              -- 原始文件字节数
  stored_path VARCHAR(500) NOT NULL,       -- StorageService objectKey（{kbId}/{docId}/{uuid}{ext}）
  status VARCHAR(16) NOT NULL,             -- 解析状态机：PARSING / SUCCESS / FAILED
  fail_reason VARCHAR(500),                -- 解析失败原因（后端透传，功能设计 4.2）
  -- 文档记住自己的分段策略与参数（上传时确定；重新解析沿用，改库默认不影响已传文档）
  split_strategy VARCHAR(32) NOT NULL,
  split_target_length INT NOT NULL,        -- 目标长度/最大段长：100~2000
  split_overlap INT NOT NULL,              -- 重叠长度：0~500 且 < 目标长度
  split_heading_level INT NOT NULL,        -- 切分到几级标题：1~6（默认 2）
  uploaded_by BIGINT NOT NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  KEY idx_document_kb (kb_id),
  KEY idx_document_status (status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 分段表：解析产出 + 人工增删改；seq 在文档内重排（功能设计 4.3）
CREATE TABLE document_chunk (
  id BIGINT NOT NULL PRIMARY KEY,
  doc_id BIGINT NOT NULL,
  seq INT NOT NULL,                        -- 文档内序号，从 1 起，增删后重排
  content TEXT NOT NULL,                   -- 分段正文，≤2000 字（编辑上限同源）
  char_count INT NOT NULL,                 -- 字数（列表列展示，冗余存储避免每次计算）
  source_ref VARCHAR(255),                 -- 来源位置：页码/章节标题链，无则 NULL（前端显示 -）
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  KEY idx_chunk_doc_seq (doc_id, seq)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 知识库级默认分段策略（上传弹窗带出库默认值，功能设计 4.2；仅影响新上传文档）
ALTER TABLE knowledge_base
  ADD COLUMN default_strategy VARCHAR(32) NOT NULL DEFAULT 'RECURSIVE_SEPARATOR',
  ADD COLUMN default_target_length INT NOT NULL DEFAULT 500,
  ADD COLUMN default_overlap INT NOT NULL DEFAULT 50,
  ADD COLUMN default_heading_level INT NOT NULL DEFAULT 2;
