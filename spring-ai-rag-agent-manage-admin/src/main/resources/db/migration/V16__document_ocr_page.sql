-- P1.2 B3：OCR 逐页结果落库，支撑任务级断点续跑（重启/页失败后从缺口页继续）
-- 同一页重跑先比对 content_hash（页 PNG 的 SHA-256）：相同则复用、不重复调侧车。
-- ocr_pages_done 不再独立计数，统一由本表行数派生（单一来源）。
-- updated_at 必须随 upsert 重写刷新：测试用「重启后第 1–6 页 updated_at 未变」排除
-- “看着续跑、其实从第 1 页重跑但很快跑完”的假象。
CREATE TABLE document_ocr_page (
  id BIGINT NOT NULL PRIMARY KEY,
  doc_id BIGINT NOT NULL,
  page_no INT NOT NULL,
  `text` MEDIUMTEXT,
  markdown TEXT,
  is_table TINYINT NOT NULL DEFAULT 0,
  content_hash VARCHAR(64) NOT NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  UNIQUE KEY uk_doc_page (doc_id, page_no),
  KEY idx_doc (doc_id),
  CONSTRAINT fk_document_ocr_page_doc FOREIGN KEY (doc_id)
      REFERENCES document (id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;