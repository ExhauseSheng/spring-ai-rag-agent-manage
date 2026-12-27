package com.example.ragagent.manage.admin.table;

import java.util.List;

/**
 * A7 入库编排挂载点：表落库成功后调用（默认 no-op；A7 换成卡片→chunk→embedding）。
 *
 * <p>本批只保证**调用时机与顺序**（SUCCESS 之后、独立事务提交之后），不产任何 chunk。</p>
 */
public interface TableIngestHook {

    /** 表已落库（tableIds 顺序 = table_index；失败时不会被调用）。 */
    void afterTablesPersisted(Long docId, List<Long> tableIds);

    /**
     * 文档删除后（A7）：默认 no-op；实现方应在 DB 事务 **afterCommit** 里删卡片
     * （DB 回滚则卡不删）。失败只能 warning，不得影响删除。
     */
    default void afterDocumentDeleted(Long docId) {
    }

    /** KB 删除后（A7）：默认 no-op；事务/失败语义同上。 */
    default void afterKbDeleted(Long kbId) {
    }
}