package com.example.ragagent.manage.admin.table;

import java.util.List;

/**
 * A6 表卡片构建（本批只定义接口与 no-op 默认实现；卡片文本格式由 A6 定）。
 */
public interface TableCardBuilder {

    /**
     * 为一张已落库的表产出卡片文本（A7 再写入 chunk/embedding）。
     *
     * @param tableId document_table.id
     * @return 卡片文本（默认实现返回空列表 = 不产卡片）
     */
    List<String> buildCards(Long tableId);
}