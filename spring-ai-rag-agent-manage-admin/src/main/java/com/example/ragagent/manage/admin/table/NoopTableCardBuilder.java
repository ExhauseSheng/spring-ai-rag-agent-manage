package com.example.ragagent.manage.admin.table;

import java.util.List;

import org.springframework.stereotype.Component;

/** A6 默认实现：不产卡片（表只落库，不参与检索/展示）。 */
@Component
public class NoopTableCardBuilder implements TableCardBuilder {

    @Override
    public List<String> buildCards(Long tableId) {
        return List.of();
    }
}