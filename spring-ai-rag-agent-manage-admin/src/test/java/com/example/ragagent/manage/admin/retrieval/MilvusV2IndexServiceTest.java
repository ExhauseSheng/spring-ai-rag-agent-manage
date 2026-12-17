package com.example.ragagent.manage.admin.retrieval;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.jdbc.core.JdbcTemplate;

import io.milvus.v2.client.MilvusClientV2;
import io.milvus.v2.service.collection.request.DropCollectionReq;
import io.milvus.v2.service.collection.request.HasCollectionReq;
import io.milvus.v2.service.vector.request.DeleteReq;
import io.milvus.v2.service.vector.request.InsertReq;

/**
 * P1.1 G1 单测：v2 索引重建幂等（drop → create → 回填）与未就绪时双写静默跳过。
 * MilvusClientV2 为纯 Mockito mock（不起真实服务）。
 */
class MilvusV2IndexServiceTest {

    private MilvusClientV2 client;
    private EmbeddingModel embeddingModel;
    private JdbcTemplate jdbc;
    private RetrievalProperties props;
    private MilvusV2IndexService service;

    @BeforeEach
    void setUp() {
        client = mock(MilvusClientV2.class);
        embeddingModel = mock(EmbeddingModel.class);
        jdbc = mock(JdbcTemplate.class);
        props = new RetrievalProperties();
        service = new MilvusV2IndexService(client, embeddingModel, jdbc, props);
    }

    private void stubDbRows(int count) {
        List<Map<String, Object>> rows = new java.util.ArrayList<>();
        for (int i = 1; i <= count; i++) {
            rows.add(Map.of(
                    "id", (long) i, "doc_id", 100L, "seq", i,
                    "content", "第" + i + "段内容", "kb_id", 2L));
        }
        when(jdbc.queryForList(Mockito.anyString())).thenReturn(rows);
    }

    @Test
    void rebuildDropsExistingCollectionThenCreatesAndBackfills() {
        // 已存在 → 先 drop（幂等）；2 条 chunk 一批回填
        when(client.hasCollection(any(HasCollectionReq.class))).thenReturn(true, false);
        stubDbRows(2);
        when(embeddingModel.embed(Mockito.<List<String>>any()))
                .thenReturn(List.of(new float[] {0.1f, 0.2f}, new float[] {0.3f, 0.4f}));

        MilvusV2IndexService.RebuildStats stats = service.rebuild();

        assertThat(stats.state()).isEqualTo("DONE");
        assertThat(stats.expected()).isEqualTo(2);
        assertThat(stats.inserted()).isEqualTo(2);
        assertThat(stats.failedBatches()).isZero();
        verify(client, times(1)).dropCollection(any(DropCollectionReq.class));
        verify(client, times(1)).createCollection(any());
        verify(client, times(1)).insert(any(InsertReq.class));
        assertThat(service.isReady()).isTrue();
    }

    @Test
    void rebuildIsIdempotentAcrossRuns() {
        // 每轮 rebuild 的 dropIfExists 都看到集合存在 → 每轮都 drop（幂等重建）
        when(client.hasCollection(any(HasCollectionReq.class))).thenReturn(true);
        stubDbRows(1);
        when(embeddingModel.embed(Mockito.<List<String>>any()))
                .thenReturn(List.of(new float[] {0.1f}));

        service.rebuild();
        MilvusV2IndexService.RebuildStats second = service.rebuild();

        // 第二次同样 drop → create → insert（幂等：集合总是从零重建）
        assertThat(second.state()).isEqualTo("DONE");
        assertThat(second.expected()).isEqualTo(1);
        verify(client, times(2)).dropCollection(any(DropCollectionReq.class));
        verify(client, times(2)).createCollection(any());
    }

    @Test
    void rebuildFailureMarksNotReadyAndKeepsVectorModeUsable() {
        when(client.hasCollection(any(HasCollectionReq.class))).thenReturn(false);
        Mockito.doThrow(new RuntimeException("milvus down"))
                .when(client).createCollection(any());

        MilvusV2IndexService.RebuildStats stats = service.rebuild();

        assertThat(stats.state()).isEqualTo("FAILED");
        assertThat(stats.error()).contains("milvus down");
        assertThat(service.isReady()).isFalse();
    }

    @Test
    void rebuildOnlyCountsChunksOfSuccessDocuments() {
        // FAILED 文档的分段不得进 v2：回填 SQL 必须带 d.status='SUCCESS'，
        // expected 只等于该 SQL 命中的行数（mock 只返回 SUCCESS 行）。
        when(client.hasCollection(any(HasCollectionReq.class))).thenReturn(false);
        stubDbRows(2);
        when(embeddingModel.embed(Mockito.<List<String>>any()))
                .thenReturn(List.of(new float[] {0.1f}, new float[] {0.2f}));

        MilvusV2IndexService.RebuildStats stats = service.rebuild();

        org.mockito.ArgumentCaptor<String> sql = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(jdbc).queryForList(sql.capture());
        assertThat(sql.getValue())
                .as("回填只取解析成功文档的分段")
                .contains("d.status = 'SUCCESS'");
        assertThat(stats.expected()).isEqualTo(2);
        assertThat(stats.inserted()).isEqualTo(2);
        assertThat(stats.state()).isEqualTo("DONE");
    }

    @Test
    void dualWriteSkippedWhenNotReady() {
        // 未就绪（从未重建）→ 双写静默跳过，不抛异常不调 Milvus
        List<Map<String, Object>> rows = List.of(Map.of(
                "id", 1L, "doc_id", 100L, "seq", 1, "content", "内容", "kb_id", 2L));

        boolean inserted = service.tryInsertBatch(2L, 100L, rows);
        service.tryDeleteByFilter("doc_id", "100");

        assertThat(inserted).isFalse();
        verify(client, never()).insert(any(InsertReq.class));
        verify(client, never()).delete(any(DeleteReq.class));
    }

    @Test
    void markReadyOnlyWhenCollectionExists() {
        when(client.hasCollection(any(HasCollectionReq.class))).thenReturn(false);
        service.markReadyIfCollectionExists();
        assertThat(service.isReady()).isFalse();

        when(client.hasCollection(any(HasCollectionReq.class))).thenReturn(true);
        service.markReadyIfCollectionExists();
        assertThat(service.isReady()).isTrue();
    }
}