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
}