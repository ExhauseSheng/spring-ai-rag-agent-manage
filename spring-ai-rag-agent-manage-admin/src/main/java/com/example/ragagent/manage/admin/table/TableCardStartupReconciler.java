package com.example.ragagent.manage.admin.table;

import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * A7 启动对账（默认关）：只对已有表的 kb 重算卡片；避免启动时大批重嵌入（{@code reconcile-on-startup=false}）。
 */
@Component
public class TableCardStartupReconciler implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(TableCardStartupReconciler.class);

    private final TableCardsProperties props;
    private final TableCardIndexService indexService;
    private final JdbcTemplate jdbc;

    public TableCardStartupReconciler(TableCardsProperties props,
                                      TableCardIndexService indexService, JdbcTemplate jdbc) {
        this.props = props;
        this.indexService = indexService;
        this.jdbc = jdbc;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (!indexService.isEnabled() || !props.isReconcileOnStartup()) {
            return;
        }
        try {
            List<Long> kbIds = jdbc.queryForList(
                    "SELECT DISTINCT kb_id FROM document_table WHERE status IN"
                            + " ('EXTRACTED','PARTIAL')", Long.class);
            for (Long kbId : kbIds) {
                indexService.reconcile(kbId);
            }
        } catch (Exception e) {
            log.warn("event=table_card phase=reconcile-startup skip reason=error");
        }
    }
}