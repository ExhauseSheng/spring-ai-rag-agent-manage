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
        when(jdbc.queryForList(Mockito.anyString())).thenAnswer(inv -> dbRows(count));
    }

    private static List<Map<String, Object>> dbRows(int count) {
        List<Map<String, Object>> rows = new java.util.ArrayList<>();
        for (int i = 1; i <= count; i++) {
            rows.add(Map.of(
                    "id", (long) i, "doc_id", 100L, "seq", i,
                    "content", "第" + i + "段内容", "kb_id", 2L));
        }
        return rows;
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

        MilvusV2IndexService.RebuildStats first = service.rebuild();
        MilvusV2IndexService.RebuildStats second = service.rebuild();

        // T-2：两轮统计必须一致（第二次若「跳过重建」，expected/inserted 会掉到 0）
        assertThat(first.state()).isEqualTo("DONE");
        assertThat(second.state()).isEqualTo("DONE");
        assertThat(first.expected()).isEqualTo(1);
        assertThat(first.inserted()).isEqualTo(1);
        assertThat(second.expected()).isEqualTo(first.expected());
        assertThat(second.inserted()).isEqualTo(first.inserted());
        // 第二轮同样 drop → create → 回填（幂等：集合总是从零重建，不因已存在而跳过）
        verify(client, times(2)).dropCollection(any(DropCollectionReq.class));
        verify(client, times(2)).createCollection(any());
        verify(client, times(2)).insert(any(InsertReq.class));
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
        // T-1（测试真实性）：mock 按 SQL 内容返回不同行——带 d.status='SUCCESS' 只返回 2 行，
        // 其它 SQL（如被改成 1=1 / 删掉 status 条件）返回 3 行。若实现丢失 status 过滤，
        // expected 会变 3 → 本用例 RED；仅断言「SQL 文本包含 status」是抓不到的。
        when(client.hasCollection(any(HasCollectionReq.class))).thenReturn(false);
        when(jdbc.queryForList(Mockito.anyString())).thenAnswer(inv -> {
            String sql = inv.getArgument(0);
            return sql.contains("d.status = 'SUCCESS'") ? dbRows(2) : dbRows(3);
        });
        when(embeddingModel.embed(Mockito.<List<String>>any()))
                .thenAnswer(inv -> {
                    List<String> texts = inv.getArgument(0);
                    List<float[]> vectors = new java.util.ArrayList<>(texts.size());
                    for (int i = 0; i < texts.size(); i++) {
                        vectors.add(new float[] {0.1f, 0.2f});
                    }
                    return vectors;
                });

        MilvusV2IndexService.RebuildStats stats = service.rebuild();

        org.mockito.ArgumentCaptor<String> sql = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(jdbc).queryForList(sql.capture());
        assertThat(sql.getValue())
                .as("回填只取解析成功文档的分段")
                .contains("d.status = 'SUCCESS'");
        assertThat(stats.expected())
                .as("expected 必须等于 SUCCESS 文档的分段数（SQL 放宽到 1=1 时为 3 → RED）")
                .isEqualTo(2);
        assertThat(stats.inserted()).isEqualTo(2);
        assertThat(stats.state()).isEqualTo("DONE");
        verify(client, times(1)).insert(any(InsertReq.class));
    }

    @Test
    void deleteChunkUsesPrimaryKeyIdsNotStringFilter() {
        // F5：单段删除必须用主键 ids（Int64 用 `id == "123"` 会类型不匹配、静默删不掉）
        when(client.hasCollection(any(HasCollectionReq.class))).thenReturn(true);
        service.markReadyIfCollectionExists();

        service.tryDeleteByIds(List.of(9001L, 9002L));

        org.mockito.ArgumentCaptor<DeleteReq> captor =
                org.mockito.ArgumentCaptor.forClass(DeleteReq.class);
        verify(client).delete(captor.capture());
        assertThat(captor.getValue().getIds()).containsExactly(9001L, 9002L);
        assertThat(captor.getValue().getFilter()).isNull();
    }

    @Test
    void deleteByFilterIsForStringFieldsOnly() {
        // doc_id / kb_id 是 VarChar，filter 形式合法
        when(client.hasCollection(any(HasCollectionReq.class))).thenReturn(true);
        service.markReadyIfCollectionExists();

        service.tryDeleteByFilter("doc_id", "100");

        org.mockito.ArgumentCaptor<DeleteReq> captor =
                org.mockito.ArgumentCaptor.forClass(DeleteReq.class);
        verify(client).delete(captor.capture());
        assertThat(captor.getValue().getFilter()).isEqualTo("doc_id == \"100\"");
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
    void rebuildExecutionGuardRejectsSecondAcquireUntilReleased() {
        // RV-001：CAS 抢占后第二次必须失败（对应接口 409）；释放后可再次抢到
        assertThat(service.tryAcquireRebuild()).isTrue();
        assertThat(service.isRunning()).isTrue();

        assertThat(service.tryAcquireRebuild()).isFalse();

        service.releaseRebuild();
        assertThat(service.isRunning()).isFalse();
        assertThat(service.tryAcquireRebuild()).isTrue();
        service.releaseRebuild();
    }

    @Test
    void staleRunningAllowsReacquireAfterTimeout() {
        // RV-001：异步任务未启动/进程重启后 running 卡住 → 超 rebuild-timeout-ms 视为僵死
        props.setRebuildTimeoutMs(-1L); // 让 runningSince 立即过期
        assertThat(service.tryAcquireRebuild()).isTrue();
        assertThat(service.isRunning()).as("超过超时的 RUNNING 不再视为运行中").isFalse();

        assertThat(service.tryAcquireRebuild())
                .as("僵死后允许重新抢占，不被 409 永久挡死")
                .isTrue();
        service.releaseRebuild();
    }

    @Test
    void rebuildAsyncAlwaysReleasesExecutionGuard() {
        // 直接调用（单测无 @Async 代理 → 同步执行）：finally 必须释放，否则永久占锁
        assertThat(service.tryAcquireRebuild()).isTrue();

        service.rebuildAsync();

        assertThat(service.isRunning()).isFalse();
        assertThat(service.tryAcquireRebuild()).isTrue();
        service.releaseRebuild();
    }

    @Test
    void currentStatusReflectsLiveReadinessNotStaleSnapshot() {
        // RV-002：进程重启后启动检查把 ready 置 true，但 progress 仍是 IDLE(false) 快照；
        // status 必须读活的 ready（否则重启后 ready 永远 false，验收失败）
        when(client.hasCollection(any(HasCollectionReq.class))).thenReturn(true);
        service.markReadyIfCollectionExists();

        assertThat(service.currentProgress().ready()).as("进度快照是旧的").isFalse();
        assertThat(service.currentStatus().ready()).as("查询状态读实时 ready").isTrue();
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