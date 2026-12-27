package com.example.ragagent.manage.admin.table;

import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.example.ragagent.manage.admin.common.LogSafe;

/**
 * A7 表卡片生命周期 hook：表落库后建卡、文档/KB 删除后按 afterCommit 清卡。
 *
 * <p><b>事务边界</b>：表持久化是独立 REQUIRES_NEW，提交后才回调；文档/KB 删除在 DB 事务内，
 * 卡片删除注册 {@code afterCommit}——DB 回滚则卡不删（与 VectorSyncService 同模式）。
 * 卡片失败只 warning，绝不影响文档/表状态。</p>
 */
@Component
public class TableCardIngestHook implements TableIngestHook {

    private static final Logger log = LoggerFactory.getLogger(TableCardIngestHook.class);

    private final TableCardIndexService cardIndexService;

    public TableCardIngestHook(TableCardIndexService cardIndexService) {
        this.cardIndexService = cardIndexService;
    }

    @Override
    public void afterTablesPersisted(Long docId, List<Long> tableIds) {
        if (docId == null) {
            return;
        }
        cardIndexService.indexDoc(docId, tableIds == null ? List.of() : tableIds);
    }

    @Override
    public void afterDocumentDeleted(Long docId) {
        if (docId == null) {
            return;
        }
        runAfterCommit("afterDocumentDeleted", docId, () -> cardIndexService.deleteDoc(docId));
    }

    @Override
    public void afterKbDeleted(Long kbId) {
        if (kbId == null) {
            return;
        }
        runAfterCommit("afterKbDeleted", kbId, () -> cardIndexService.deleteKb(kbId));
    }

    /** 事务内 → afterCommit；无事务 → 立即执行；异常只 warning。 */
    private void runAfterCommit(String phase, Long id, Runnable action) {
        Runnable guarded = () -> {
            try {
                action.run();
            } catch (Exception e) {
                log.warn("event=table_card phase={} id={} reason={}", phase, id,
                        LogSafe.reason(LogSafe.TABLE_CARD_FAILED, e));
            }
        };
        try {
            if (TransactionSynchronizationManager.isSynchronizationActive()) {
                TransactionSynchronizationManager.registerSynchronization(
                        new TransactionSynchronization() {
                            @Override
                            public void afterCommit() {
                                guarded.run();
                            }
                        });
                return;
            }
        } catch (Exception e) {
            log.warn("event=table_card phase={} id={} register=skip reason={}", phase, id,
                    LogSafe.reason(LogSafe.TABLE_CARD_FAILED, e));
        }
        guarded.run();
    }
}