package com.example.ragagent.manage.admin.table;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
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
import com.example.ragagent.manage.admin.table.TableCardRepository.TableMeta;

/** A6 检索：向量+精确取 max、kb/状态校验丢弃孤儿、embedding 失败回落精确、默认关为空。 */
class MilvusTableCardSearchServiceTest {

    private TableCardsProperties props;
    private TableCardRepository repository;
    private CardIndex index;
    private EmbeddingModel embeddingModel;
    private MilvusTableCardSearchService service;

    @BeforeEach
    void setUp() {
        props = new TableCardsProperties();
        props.setEnabled(true);
        repository = mock(TableCardRepository.class);
        index = mock(CardIndex.class);
        embeddingModel = mock(EmbeddingModel.class);
        service = new MilvusTableCardSearchService(props, repository, index, embeddingModel);
        when(index.isReady()).thenReturn(true);
        when(embeddingModel.embed(any(String.class))).thenReturn(new float[]{0.1f});
    }

    private static TableMeta meta(long tableId, long kbId, String caption) {
        StoredTable table = new StoredTable(tableId, kbId, 2L, caption, "sheet:x", "x", 1, 6,
                "PARTIAL", 1);
        List<StoredColumn> columns = List.of(new StoredColumn(0, "班级", "班级", "TEXT", "DIM",
                false), new StoredColumn(1, "神秘列Z", "神秘列z", "TEXT", "TEXT", true));
        return new TableMeta(table, columns);
    }

    @Test
    void mergesVectorAndExactByMaxScore() {
        when(index.search(eq(1L), any(float[].class), anyInt())).thenReturn(
                List.of(new CardIndex.Hit(11L, 0.60), new CardIndex.Hit(12L, 0.55)));
        Map<Long, Double> exact = new LinkedHashMap<>();
        exact.put(11L, 0.85);
        exact.put(12L, 0.70);
        when(repository.exactCandidates(eq(1L), any(), anyInt())).thenReturn(exact);
        when(repository.findValidTable(11L, 1L)).thenReturn(meta(11L, 1L, "一年级三班花名册"));
        when(repository.findValidTable(12L, 1L)).thenReturn(meta(12L, 1L, "一年级四班花名册"));

        List<TableSearchService.TableHit> hits = service.searchTables(1L, "一年级三班有多少人", 5);

        assertThat(hits).hasSize(2);
        assertThat(hits.get(0).tableId()).isEqualTo(11L);
        assertThat(hits.get(0).score()).isEqualTo(0.85);
        assertThat(hits.get(0).columns()).extracting(TableSearchService.ColumnSummary::headerText)
                .containsExactly("班级", "神秘列Z");
        assertThat(hits.get(0).columns().get(1).needsReview()).isTrue();
        assertThat(hits.get(0).rowCount()).isEqualTo(6);
    }

    @Test
    void dropsOrphanCardsOrWrongKb() {
        when(index.search(eq(1L), any(float[].class), anyInt()))
                .thenReturn(List.of(new CardIndex.Hit(11L, 0.9), new CardIndex.Hit(99L, 0.8)));
        when(repository.exactCandidates(anyLong(), any(), anyInt())).thenReturn(Map.of());
        when(repository.findValidTable(11L, 1L)).thenReturn(meta(11L, 1L, "花名册"));
        when(repository.findValidTable(99L, 1L)).thenReturn(null);
        // 变异「不校验 kb」会退化为 findTable+findColumns：这里也备好跨 kb 表的真实行
        when(repository.findTable(99L)).thenReturn(new StoredTable(99L, 2L, 2L, "别的库",
                "sheet:y", "y", 1, 3, "PARTIAL", 1));
        when(repository.findColumns(99L)).thenReturn(List.of(new StoredColumn(0, "班级", "班级",
                "TEXT", "DIM", false)));

        List<TableSearchService.TableHit> hits = service.searchTables(1L, "花名册", 5);

        assertThat(hits).extracting(TableSearchService.TableHit::tableId).containsExactly(11L);
    }

    @Test
    void fallsBackToExactWhenEmbeddingFails() {
        when(embeddingModel.embed(any(String.class))).thenThrow(new IllegalStateException("down"));
        when(repository.exactCandidates(eq(1L), any(), anyInt()))
                .thenReturn(Map.of(11L, 0.85));
        when(repository.findValidTable(11L, 1L)).thenReturn(meta(11L, 1L, "花名册"));

        List<TableSearchService.TableHit> hits = service.searchTables(1L, "花名册", 5);

        assertThat(hits).hasSize(1);
        assertThat(hits.get(0).score()).isEqualTo(0.85);
    }

    @Test
    void disabledReturnsEmpty() {
        props.setEnabled(false);

        assertThat(service.searchTables(1L, "花名册", 5)).isEmpty();
    }

    @Test
    void reservedCollectionDisablesSearch() {
        props.setCollectionName("kb_chunks_v2");

        assertThat(service.isEnabled()).isFalse();
        assertThat(service.searchTables(1L, "花名册", 5)).isEmpty();

        verifyNoInteractions(repository, index, embeddingModel);
    }

    @Test
    void invalidQueryOrTopK() {
        assertThat(service.searchTables(1L, "  ", 5)).isEmpty();
        assertThat(service.searchTables(1L, "x".repeat(201), 5)).isEmpty();
        when(repository.exactCandidates(anyLong(), any(), anyInt())).thenReturn(Map.of());
        when(index.isReady()).thenReturn(false);
        when(index.ensureReady()).thenReturn(false);
        service.searchTables(1L, "花名册", 100);
        org.mockito.Mockito.verify(repository).exactCandidates(eq(1L), any(), eq(40));
    }
}