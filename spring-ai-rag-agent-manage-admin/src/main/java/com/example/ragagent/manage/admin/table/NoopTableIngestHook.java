package com.example.ragagent.manage.admin.table;

import java.util.List;

/** 参考实现（A7 起由 {@link TableCardIngestHook} 提供唯一 bean）：不产卡片/chunk。 */
public class NoopTableIngestHook implements TableIngestHook {

    @Override
    public void afterTablesPersisted(Long docId, List<Long> tableIds) {
        // 故意空白：A7 才会把表卡片写入 chunk/embedding
    }
}