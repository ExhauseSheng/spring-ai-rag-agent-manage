package com.example.ragagent.manage.admin.table;

import java.util.List;

/**
 * 表格持久化（独立事务）。
 *
 * <p><b>replace 语义</b>：同一事务内「删旧表 → 插入新表 → 更新 document.table_*」。
 * 失败回滚时旧表保持原样（§8.2），调用方只拿到 {@code status=FAILED/PARTIAL} 与 warning。</p>
 */
public interface TablePersistenceService {

    /**
     * @param docId      文档 ID（旧表按 doc_id 删除；新表 kb_id 从 document 反查）
     * @param extraction 提取结果（含表级 status/warnings）
     * @return 落库结果（tableIds 供 A7 hook 使用；status 是文档级表格状态）
     */
    TablePersistResult replace(Long docId, TableExtractionResult extraction);

    /**
     * @param tableIds  本次写入的 document_table.id（顺序 = table_index）
     * @param tableCount 有效表数（EXTRACTED/READY）
     * @param status     文档级状态：EXTRACTED/PARTIAL/FAILED/NONE/UNSUPPORTED
     * @param warn       稳定 warning 摘要（不含内容）
     */
    record TablePersistResult(List<Long> tableIds, int tableCount, String status, String warn) {
    }
}