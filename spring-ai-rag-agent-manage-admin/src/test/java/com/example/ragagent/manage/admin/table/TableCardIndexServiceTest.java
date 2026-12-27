package com.example.ragagent.manage.admin.table;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.embedding.EmbeddingModel;

import com.example.ragagent.manage.admin.table.TableCardRepository.StoredColumn;
import com.example.ragagent.manage.admin.table.TableCardRepository.StoredTable;

/** A7 编排：build→embed→upsert→删旧卡、版本相同跳过、失败不抛、默认关零动作。 */
class TableCardIndexServiceTest {

    private TableCardsProperties props;
    private TableCardRepository repository;
    private CardIndex index;
    private EmbeddingModel embeddingModel;
    private TableCardIndexService service;

    @BeforeEach
    void setUp() {
        props = new TableCardsProperties();
        props.setEnabled(true);
        repository = mock(TableCardRepository.class);
        index = mock(CardIndex.class);
        embeddingModel = mock(EmbeddingModel.class);
        service = new TableCardIndexService(props, repository,
                new TableCardTextBuilder(props), index, embeddingModel);
        when(index.ensureReady()).thenReturn(true);
        when(embeddingModel.embed(anyList())).thenAnswer(inv -> {
            List<?> texts = inv.getArgument(0);
            List<float[]> vectors = new java.util.ArrayList<>();
            for (int i = 0; i < texts.size(); i++) {
                vectors.add(new float[]{0.1f, 0.2f});
            }
            return vectors;
        });
        when(repository.findColumns(anyLong())).thenReturn(List.of(
                new StoredColumn(0, "班级", "班级", "TEXT", "DIM", false)));
        when(repository.findSamples(anyLong(), anyInt(), anySet(), anyInt()))
                .thenReturn(Map.of(0, List.of("三班")));
    }

    private static StoredTable table(long tableId, long docId) {
        return new StoredTable(tableId, 1L, docId, "一年级三班花名册", "sheet:花名册", "花名册",
                1, 6, "PARTIAL", 1);
    }

    @Test
    void upsertsNewCardsAndDeletesStaleIds() {
        when(repository.findTables(eq(2L), anyList())).thenReturn(
                List.of(table(11L, 2L), table(12L, 2L)));
        Map<Long, String> existing = new LinkedHashMap<>();
        existing.put(99L, "v1:old");
        when(index.versionsByDoc(2L)).thenReturn(existing);

        service.indexDoc(2L, List.of(11L, 12L));

        verify(index).upsert(anyList());
        verify(index).deleteByIds(List.of(99L));
    }

    @Test
    void skipsEmbeddingWhenCardVersionUnchanged() {
        TableCardRepository tableRepo = repository;
        when(tableRepo.findTables(eq(2L), anyList())).thenReturn(List.of(table(11L, 2L)));
        TableCardsProperties p = props;
        TableCardTextBuilder builder = new TableCardTextBuilder(p);
        StoredColumn col = new StoredColumn(0, "班级", "班级", "TEXT", "DIM", false);
        String version = builder.build(table(11L, 2L), List.of(col),
                Map.of(0, List.of("三班"))).cardVersion();
        when(index.versionsByDoc(2L)).thenReturn(Map.of(11L, version));

        service.indexDoc(2L, List.of(11L));

        verifyNoInteractions(embeddingModel);
        verify(index, never()).upsert(anyList());
        verify(index, never()).deleteByIds(anyList());
    }

    @Test
    void embeddingFailureDoesNotThrowAndKeepsGoing() {
        when(repository.findTables(eq(2L), anyList())).thenReturn(List.of(table(11L, 2L)));
        when(embeddingModel.embed(anyList())).thenThrow(new IllegalStateException("ollama down"));

        assertThatCode(() -> service.indexDoc(2L, List.of(11L))).doesNotThrowAnyException();
        verify(index, never()).upsert(anyList());
    }

    @Test
    void disabledDoesNothing() {
        props.setEnabled(false);

        service.indexDoc(2L, List.of(11L));
        service.deleteDoc(2L);
        service.reconcile(2L);

        verifyNoInteractions(repository, index, embeddingModel);
    }

    @Test
    void reservedCollectionDisablesService() {
        props.setCollectionName("kb_chunks_v2");

        assertThat(service.isEnabled()).isFalse();
        service.indexDoc(2L, List.of(11L));
        service.deleteDoc(2L);
        service.deleteKb(1L);
        service.deleteTable(11L);
        service.reconcile(1L);
        assertThat(service.preview(11L)).isEmpty();

        verifyNoInteractions(repository, index, embeddingModel);
    }

    @Test
    void deletesCardsForTablesWithoutUsableColumns() {
        when(repository.findTables(eq(2L), anyList())).thenReturn(List.of(table(11L, 2L)));
        when(repository.findColumns(11L)).thenReturn(List.of(
                new StoredColumn(0, "神秘列Z", "神秘列z", "TEXT", "TEXT", true)));
        when(index.versionsByDoc(2L)).thenReturn(Map.of(11L, "v1:old"));

        service.indexDoc(2L, List.of(11L));

        verify(index).deleteByIds(List.of(11L));
        verify(index, never()).upsert(anyList());
    }

    @Test
    void reconcileDeletesCardsForRemovedTables() {
        when(repository.findUsableTables(1L)).thenReturn(List.of(table(11L, 2L)));
        when(index.versionsByKb(1L)).thenReturn(Map.of(11L, "", 77L, "v1:gone"));

        service.reconcile(1L);

        verify(index).upsert(anyList());
        verify(index).deleteByIds(List.of(77L));
    }

    @Test
    void reconcileSkippedWhenIndexNotReady() {
        when(index.ensureReady()).thenReturn(false);

        service.reconcile(1L);

        verify(repository, times(0)).findUsableTables(anyLong());
    }
}