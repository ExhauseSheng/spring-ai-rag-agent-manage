package com.example.ragagent.manage.admin.table;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import io.milvus.v2.client.MilvusClientV2;
import io.milvus.v2.service.collection.request.HasCollectionReq;
import io.milvus.v2.service.vector.response.QueryResp;

/** P1 共享集合名守卫 + P2 ensureReady 冷却重试与 schema 校验。 */
class MilvusCardIndexGuardTest {

    private static TableCardsProperties props(String name) {
        TableCardsProperties props = new TableCardsProperties();
        props.setEnabled(true);
        props.setCollectionName(name);
        return props;
    }

    @Test
    void reservedCollectionNamesAreRefused() {
        for (String name : new String[]{"kb_chunks", "KB_CHUNKS_V2", "kb_chunks_e2e", " "}) {
            MilvusClientV2 client = mock(MilvusClientV2.class);
            MilvusCardIndex index = new MilvusCardIndex(client, props(name));

            assertThat(index.ensureReady()).as(name).isFalse();
            assertThat(index.isReady()).isFalse();
            assertThat(index.upsert(List.of(new CardIndex.CardRecord(1L, 1L, 1L, 1, "v",
                    new float[]{0.1f})))).isFalse();
            assertThat(index.deleteByDoc(1L)).isFalse();
            assertThat(index.deleteByKb(1L)).isFalse();
            assertThat(index.deleteByIds(List.of(1L))).isFalse();
            assertThat(index.search(1L, new float[]{0.1f}, 5)).isEmpty();
            verifyNoInteractions(client);
        }
    }

    @Test
    void normalNameCreatesCollection() {
        MilvusClientV2 client = mock(MilvusClientV2.class);
        when(client.hasCollection(any(HasCollectionReq.class))).thenReturn(false);
        MilvusCardIndex index = new MilvusCardIndex(client, props("kb_table_cards_ok"));

        assertThat(index.ensureReady()).isTrue();
        verify(client).createCollection(any());
        verify(client).loadCollection(any());
    }

    @Test
    void failureRetriesAfterCooldown() {
        MilvusClientV2 client = mock(MilvusClientV2.class);
        when(client.hasCollection(any(HasCollectionReq.class)))
                .thenThrow(new IllegalStateException("milvus down"))
                .thenReturn(false);
        TableCardsProperties props = props("kb_table_cards_retry");
        props.setRetryCooldownMs(1);
        MilvusCardIndex index = new MilvusCardIndex(client, props);

        assertThat(index.ensureReady()).isFalse();
        sleep(5);
        assertThat(index.ensureReady()).as("冷却后可重试成功").isTrue();
        verify(client, times(2)).hasCollection(any(HasCollectionReq.class));
    }

    @Test
    void existingCollectionWithWrongDimensionIsDisabled() {
        MilvusClientV2 client = mock(MilvusClientV2.class);
        when(client.hasCollection(any(HasCollectionReq.class))).thenReturn(true);
        QueryResp resp = mock(QueryResp.class);
        QueryResp.QueryResult result = mock(QueryResp.QueryResult.class);
        Map<String, Object> entity = new LinkedHashMap<>();
        entity.put("id", 1L);
        entity.put("kb_id", "1");
        entity.put("doc_id", "1");
        entity.put("table_id", 1L);
        entity.put("schema_version", 1);
        entity.put("card_version", "v1:x");
        entity.put("embedding", java.util.Collections.nCopies(512, 0.1f));
        when(result.getEntity()).thenReturn(entity);
        when(resp.getQueryResults()).thenReturn(List.of(result));
        when(client.query(any())).thenReturn(resp);
        MilvusCardIndex index = new MilvusCardIndex(client, props("kb_table_cards_bad"));

        assertThat(index.ensureReady()).isFalse();
        assertThat(index.isReady()).isFalse();
    }

    @Test
    void emptyCollectionCannotValidateDimensionButIsAllowed() {
        MilvusClientV2 client = mock(MilvusClientV2.class);
        when(client.hasCollection(any(HasCollectionReq.class))).thenReturn(true);
        QueryResp resp = mock(QueryResp.class);
        when(resp.getQueryResults()).thenReturn(List.of());
        when(client.query(any())).thenReturn(resp);
        MilvusCardIndex index = new MilvusCardIndex(client, props("kb_table_cards_empty"));

        assertThat(index.ensureReady()).isTrue();
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}