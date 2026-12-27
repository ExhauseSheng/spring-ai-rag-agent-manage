package com.example.ragagent.manage.admin.table;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.embedding.EmbeddingModel;

import com.example.ragagent.manage.admin.table.TableCardRepository.StoredColumn;
import com.example.ragagent.manage.admin.table.TableCardRepository.StoredTable;

/** P2-5：upsert/delete 失败 → 标记待对账，下一次 reconcile 重试一次并清除标记。 */
class TableCardIndexRetryTest {

    private TableCardsProperties props;
    private TableCardRepository repository;
    private CardIndex index;
    private TableCardIndexService service;

    @BeforeEach
    void setUp() {
        props = new TableCardsProperties();
        props.setEnabled(true);
        repository = mock(TableCardRepository.class);
        index = mock(CardIndex.class);
        EmbeddingModel embeddingModel = mock(EmbeddingModel.class);
        service = new TableCardIndexService(props, repository,
                new TableCardTextBuilder(props), index, embeddingModel);
        when(index.ensureReady()).thenReturn(true);
        when(embeddingModel.embed(anyList())).thenReturn(List.of(new float[]{0.1f}));
        when(repository.findColumns(anyLong())).thenReturn(List.of(
                new StoredColumn(0, "班级", "班级", "TEXT", "DIM", false)));
        when(repository.findSamples(anyLong(), anyInt(), anySet(), anyInt()))
                .thenReturn(Map.of(0, List.of("三班")));
        when(repository.findTableByDoc(2L)).thenReturn(table(11L, 2L));
        when(repository.findTables(eq(2L), anyList())).thenReturn(List.of(table(11L, 2L)));
    }

    private static StoredTable table(long tableId, long docId) {
        return new StoredTable(tableId, 1L, docId, "一年级三班花名册", "sheet:花名册", "花名册",
                1, 6, "PARTIAL", 1);
    }

    @Test
    void upsertFailureMarksPendingThenReconcileRetries() {
        when(index.upsert(anyList())).thenReturn(false);
        when(index.versionsByDoc(2L)).thenReturn(Map.of());

        service.indexDoc(2L, List.of(11L));

        assertThat(service.pendingCount()).isEqualTo(1);

        when(repository.findUsableTables(1L)).thenReturn(List.of(table(11L, 2L)));
        when(repository.findTableIdsByDoc(2L)).thenReturn(List.of(11L));
        when(index.versionsByKb(1L)).thenReturn(Map.of());
        when(index.upsert(anyList())).thenReturn(true);

        service.reconcile(1L);

        assertThat(service.pendingCount()).as("reconcile 重试成功后清标记").isZero();
    }

    @Test
    void successfulIndexClearsPending() {
        when(index.versionsByDoc(2L)).thenReturn(Map.of());
        when(index.upsert(anyList())).thenReturn(false);
        service.indexDoc(2L, List.of(11L));
        assertThat(service.pendingCount()).isEqualTo(1);

        when(index.upsert(anyList())).thenReturn(true);
        service.indexDoc(2L, List.of(11L));

        assertThat(service.pendingCount()).isZero();
    }

    private static long anyLong() {
        return org.mockito.ArgumentMatchers.anyLong();
    }
}