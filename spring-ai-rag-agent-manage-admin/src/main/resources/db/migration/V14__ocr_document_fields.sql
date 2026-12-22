-- P1.2-S39/S40：OCR 接入真实上传流程（只加可空列 + 普通索引，不改既有列）
-- 幂等去重：content_hash 为原始文件字节的 SHA-256（仅新上传写入；存量行为 NULL）
-- 状态：ocr_status ∈ PENDING/RUNNING/SUCCESS/PARTIAL/FAILED，NULL = 无需 OCR
ALTER TABLE document
    ADD COLUMN content_hash CHAR(64) NULL COMMENT '原始文件字节 SHA-256（上传去重；存量 NULL）',
    ADD COLUMN ocr_status VARCHAR(16) NULL COMMENT 'OCR 状态：PENDING/RUNNING/SUCCESS/PARTIAL/FAILED；NULL=无需 OCR',
    ADD COLUMN ocr_pages_total INT NULL COMMENT '需 OCR 的总页数',
    ADD COLUMN ocr_pages_done INT NULL COMMENT '已完成 OCR 的页数（进度）',
    ADD COLUMN ocr_engine VARCHAR(32) NULL COMMENT 'OCR 引擎版本常量（如 paddle-gpu-3.3.1-v1）',
    ADD COLUMN ocr_fail_reason VARCHAR(500) NULL COMMENT 'OCR 失败/部分失败原因（含失败页号）';

-- 普通索引（不加唯一键：存量 NULL/历史重复会让迁移失败，去重放应用层）
CREATE INDEX idx_doc_kb_hash ON document (kb_id, content_hash);