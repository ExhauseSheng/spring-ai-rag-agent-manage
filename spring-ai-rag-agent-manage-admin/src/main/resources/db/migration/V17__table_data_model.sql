-- =====================================================================
-- V17（Batch1）：表格数据模型。只新增表与 document 可空列，不改既有列语义。
-- 字符集/引擎与既有表一致；ID 由应用雪花算法生成（无 AUTO_INCREMENT）。
-- 级联：document 删 → table → row → cell/column；knowledge_base 删 → column_synonym/qa_tool_state。
-- =====================================================================

ALTER TABLE document
  ADD COLUMN table_extract_status VARCHAR(16) NULL DEFAULT NULL
      COMMENT 'NULL=未尝试/关闭；NONE/EXTRACTED/PARTIAL/FAILED/REVIEW/UNSUPPORTED',
  ADD COLUMN table_count INT NOT NULL DEFAULT 0
      COMMENT '只统计 status IN (EXTRACTED, READY) 的表数；REJECTED/NEEDS_REVIEW 不计（§8.3）',
  ADD COLUMN table_extract_warn VARCHAR(500) NULL
      COMMENT '表格抽取/落库告警摘要（稳定 code，不含单元格内容）';

CREATE TABLE document_table (
  id BIGINT NOT NULL PRIMARY KEY,
  kb_id BIGINT NOT NULL,
  doc_id BIGINT NOT NULL,
  table_index INT NOT NULL COMMENT '文档内顺序，0 起',
  caption VARCHAR(500) NULL COMMENT '表标题（前置段落/标题链/sheet 名派生）',
  source_type VARCHAR(16) NOT NULL COMMENT 'DOCX/MD（XLSX 下一批）',
  source_ref VARCHAR(255) NULL COMMENT '标题链/页码/sheet:名称 等来源展示值',
  sheet_name VARCHAR(255) NULL COMMENT 'xlsx sheet 名；其它为 NULL',
  page_no INT NULL COMMENT 'PDF/OCR 预留；本批为 NULL',
  header_row_count INT NOT NULL DEFAULT 0 COMMENT '表头行数（0=无表头）',
  column_count INT NOT NULL DEFAULT 0 COMMENT '逻辑列数（含合并展开后的网格列）',
  data_row_count INT NOT NULL DEFAULT 0 COMMENT '数据行数（不含表头）',
  cell_count INT NOT NULL DEFAULT 0 COMMENT '非空单元格数（不含空占位）',
  merged_cell_count INT NOT NULL DEFAULT 0 COMMENT '属于合并区域的单元格数（含展开副本）',
  status VARCHAR(16) NOT NULL DEFAULT 'EXTRACTED'
      COMMENT 'EXTRACTED/READY/NEEDS_REVIEW/REJECTED；A7 可置 INDEXED',
  confidence DECIMAL(4,3) NULL COMMENT '表级置信度 0..1',
  extractor_version VARCHAR(32) NOT NULL COMMENT '如 poi-6.0.0-docx-1 / md-1',
  schema_version INT NOT NULL DEFAULT 1 COMMENT '表模型版本，后续迁移递增',
  warnings_json TEXT NULL COMMENT 'JSON 数组：稳定 code+计数，不含原文',
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  UNIQUE KEY uk_doc_table (doc_id, table_index),
  KEY idx_table_kb (kb_id),
  KEY idx_table_status (doc_id, status),
  CONSTRAINT fk_table_doc FOREIGN KEY (doc_id)
      REFERENCES document (id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE document_table_row (
  id BIGINT NOT NULL PRIMARY KEY,
  table_id BIGINT NOT NULL,
  row_index INT NOT NULL COMMENT '逻辑行号，0 起',
  source_row_no INT NULL COMMENT '原始行号（docx/md 文档内行号）',
  row_type VARCHAR(16) NOT NULL DEFAULT 'DATA'
      COMMENT 'HEADER/GROUP/DATA/TOTAL/FOOTER',
  cell_count INT NOT NULL DEFAULT 0 COMMENT '本行非空单元格数',
  confidence DECIMAL(4,3) NULL,
  warnings_json TEXT NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  UNIQUE KEY uk_table_row (table_id, row_index),
  KEY idx_row_type (table_id, row_type),
  CONSTRAINT fk_row_table FOREIGN KEY (table_id)
      REFERENCES document_table (id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE document_table_column (
  id BIGINT NOT NULL PRIMARY KEY,
  table_id BIGINT NOT NULL,
  col_index INT NOT NULL COMMENT '逻辑列号，0 起',
  header_text VARCHAR(500) NULL COMMENT '首行原始表头',
  header_path VARCHAR(1000) NULL COMMENT '多行表头合并后的路径（"一级 / 二级"）',
  normalized_name VARCHAR(128) NULL COMMENT '归一化后的列名（A5）',
  inferred_type VARCHAR(16) NULL COMMENT 'TEXT/NUMBER/MONEY/DATE/DATETIME/BOOL/MIXED/EMPTY',
  type_confidence DECIMAL(4,3) NULL,
  semantic_group VARCHAR(32) NULL COMMENT 'TIME/ID/DIM/MEASURE/TEXT/BOOL',
  group_confidence DECIMAL(4,3) NULL,
  dictionary_source VARCHAR(16) NOT NULL DEFAULT 'NONE'
      COMMENT 'SEED/KB_OVERRIDE/LLM/NONE',
  dictionary_reason VARCHAR(255) NULL COMMENT '稳定原因码/小写说明，不含样例值',
  needs_review TINYINT NOT NULL DEFAULT 0 COMMENT '1=低置信/冲突，需人工确认',
  align VARCHAR(8) NULL COMMENT 'LEFT/CENTER/RIGHT（md/xlsx 对齐；其它 NULL）',
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  UNIQUE KEY uk_table_col (table_id, col_index),
  CONSTRAINT fk_col_table FOREIGN KEY (table_id)
      REFERENCES document_table (id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE document_table_cell (
  id BIGINT NOT NULL PRIMARY KEY,
  table_id BIGINT NOT NULL,
  row_id BIGINT NOT NULL,
  row_index INT NOT NULL,
  col_index INT NOT NULL,
  value_text VARCHAR(4000) NULL COMMENT '显示值（已归一换行；≤4000 字）',
  value_num DECIMAL(38,10) NULL COMMENT '数值/金额（可解析时）',
  value_date DATETIME(3) NULL COMMENT '日期/时间（按 app.table.extraction.timezone）',
  value_epoch_ms BIGINT NULL COMMENT '日期/时间的 epoch 毫秒（跨时区/1904 系统可复算）',
  value_type VARCHAR(16) NOT NULL DEFAULT 'EMPTY'
      COMMENT 'TEXT/NUMBER/MONEY/DATE/DATETIME/BOOL/EMPTY/ERROR',
  raw_text VARCHAR(1000) NULL COMMENT '原始显示值/公式文本（诊断用）',
  is_merged TINYINT NOT NULL DEFAULT 0 COMMENT '1=属于合并区域（含 origin）',
  merge_origin_row INT NULL,
  merge_origin_col INT NULL,
  merge_row_span INT NOT NULL DEFAULT 1,
  merge_col_span INT NOT NULL DEFAULT 1,
  confidence DECIMAL(4,3) NULL,
  warnings_json TEXT NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  UNIQUE KEY uk_row_col (row_id, col_index),
  KEY idx_cell_pos (table_id, row_index, col_index),
  KEY idx_cell_col_text (table_id, col_index, value_text(191)),
  KEY idx_cell_col_num (table_id, col_index, value_num),
  CONSTRAINT fk_cell_row FOREIGN KEY (row_id)
      REFERENCES document_table_row (id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 列字典：仅库级覆盖（全局种子在 resources/table/column-dictionary.tsv，不落库）
CREATE TABLE column_synonym (
  id BIGINT NOT NULL PRIMARY KEY,
  kb_id BIGINT NOT NULL,
  canonical_name VARCHAR(128) NOT NULL COMMENT '规范列名',
  synonym VARCHAR(128) NOT NULL COMMENT '原始同义词/别名',
  synonym_norm VARCHAR(128) NOT NULL COMMENT '归一化后的同义词（唯一键）',
  target_type VARCHAR(16) NULL COMMENT '覆盖类型（NULL=不覆盖）',
  target_group VARCHAR(32) NULL COMMENT '覆盖语义分组（NULL=不覆盖）',
  source VARCHAR(16) NOT NULL DEFAULT 'MANUAL' COMMENT 'MANUAL/IMPORT/LLM_APPROVED',
  active TINYINT NOT NULL DEFAULT 1,
  created_by BIGINT NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  UNIQUE KEY uk_kb_syn (kb_id, synonym_norm),
  KEY idx_kb_canonical (kb_id, canonical_name),
  CONSTRAINT fk_syn_kb FOREIGN KEY (kb_id)
      REFERENCES knowledge_base (id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 多轮工具状态（A 批建表；A6/A7 使用，TTL 清理）
CREATE TABLE qa_tool_state (
  id BIGINT NOT NULL PRIMARY KEY,
  session_id VARCHAR(255) NOT NULL DEFAULT '' COMMENT '空串=无会话（recall-test/内部）',
  user_id BIGINT NULL,
  kb_id BIGINT NOT NULL,
  tool_name VARCHAR(64) NOT NULL,
  state_key VARCHAR(128) NOT NULL COMMENT '会话内业务键（如问题指纹/游标）',
  state_json MEDIUMTEXT NOT NULL COMMENT '工具状态 JSON（应用层限 1MB）',
  status VARCHAR(16) NOT NULL DEFAULT 'ACTIVE' COMMENT 'ACTIVE/CONSUMED/EXPIRED',
  schema_version INT NOT NULL DEFAULT 1,
  expires_at DATETIME NOT NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  UNIQUE KEY uk_tool_state (session_id, tool_name, state_key),
  KEY idx_tool_expire (status, expires_at),
  KEY idx_tool_kb (kb_id),
  CONSTRAINT fk_tool_kb FOREIGN KEY (kb_id)
      REFERENCES knowledge_base (id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;