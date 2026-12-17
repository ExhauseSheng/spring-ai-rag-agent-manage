-- P1.1-S15 F6：qa_trace.hits_json 扩容 + 全局时间线索引
-- V8 已 push，保持不可变；本迁移只做 ALTER / 新增索引。
--
-- 1) TEXT（64KB）在 20 段×2000 字深池下可能溢出：升 MEDIUMTEXT（16MB）。
--    另在写入侧把每段 content 截到 500 字（TraceHits.TRACE_CONTENT_MAX_CHARS），
--    保证单行稳定在 ~10KB 级。
ALTER TABLE qa_trace MODIFY COLUMN hits_json MEDIUMTEXT;

-- 2) 列表页按时间倒序翻页（order by created_at desc, id desc）缺可用索引；
--    (created_at, id) 覆盖全局时间线（kb/user 维度已有 V8 的复合索引）。
CREATE INDEX idx_qa_trace_time ON qa_trace (created_at, id);

-- 3) eval_run_case.hits_json 同样有 TEXT（64KB）溢出风险（S17 尾巴）：
--    EvalService.compactHits 为评测详情保留全量 content（不截断），库 topN≥11 的长分段
--    单行可超 64KB → 插入失败 → 整个 run 变 FAILED。与 qa_trace 一样升 MEDIUMTEXT。
ALTER TABLE eval_run_case MODIFY COLUMN hits_json MEDIUMTEXT;