package com.example.ragagent.manage.admin.table;

import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** A7 hook：表落库建卡；删文档/KB 有事务 → afterCommit，无事务 → 立即。 */
class TableCardIngestHookTest {

    private TableCardIndexService indexService;
    private TableCardIngestHook hook;

    @BeforeEach
    void setUp() {
        indexService = mock(TableCardIndexService.class);
        hook = new TableCardIngestHook(indexService);
    }

    @AfterEach
    void tearDown() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    void afterTablesPersistedIndexesDoc() {
        hook.afterTablesPersisted(2L, List.of(11L, 12L));

        verify(indexService).indexDoc(2L, List.of(11L, 12L));
    }

    @Test
    void withoutTransactionDeletesImmediately() {
        hook.afterDocumentDeleted(2L);
        hook.afterKbDeleted(1L);

        verify(indexService).deleteDoc(2L);
        verify(indexService).deleteKb(1L);
    }

    @Test
    void withActiveTransactionDefersUntilAfterCommit() {
        TransactionSynchronizationManager.initSynchronization();

        hook.afterDocumentDeleted(2L);

        verify(indexService, never()).deleteDoc(2L);
        for (TransactionSynchronization synchronization :
                TransactionSynchronizationManager.getSynchronizations()) {
            synchronization.afterCommit();
        }
        verify(indexService).deleteDoc(2L);
    }

    @Test
    void hookFailureIsSwallowed() {
        org.mockito.Mockito.doThrow(new IllegalStateException("milvus down"))
                .when(indexService).deleteDoc(2L);

        hook.afterDocumentDeleted(2L);   // 不应抛出

        verify(indexService).deleteDoc(2L);
    }
}