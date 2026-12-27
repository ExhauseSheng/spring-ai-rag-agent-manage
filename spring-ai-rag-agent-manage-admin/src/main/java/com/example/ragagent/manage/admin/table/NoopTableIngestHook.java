package com.example.ragagent.manage.admin.table;

import java.util.List;

import org.springframework.stereotype.Component;

/** A7 默认实现：不产卡片/chunk（B1 只落表，检索零影响）。 */
@Component
public class NoopTableIngestHook implements TableIngestHook {

    @Override
    public void afterTablesPersisted(Long docId, List<Long> tableIds) {
        // 故意空白：A7 才会把表卡片写入 chunk/embedding
    }
}