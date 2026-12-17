package com.example.ragagent.manage.admin.retrieval;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.concurrent.RejectedExecutionException;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import com.example.ragagent.manage.admin.common.Result;

/**
 * P1.1-S11 RV-001 接口语义单测：重建执行权抢占失败 = 真 HTTP 409，
 * 线程池拒绝（AbortPolicy）= 真 HTTP 503，两者语义不混用且都要释放执行权。
 */
class RetrievalAdminControllerTest {

    private MilvusV2IndexService indexService;
    private RetrievalAdminController controller;

    @BeforeEach
    void setUp() {
        indexService = mock(MilvusV2IndexService.class);
        controller = new RetrievalAdminController(indexService);
    }

    @Test
    void secondRebuildReturnsRealHttp409AndNeverSubmits() {
        when(indexService.tryAcquireRebuild()).thenReturn(false);

        ResponseEntity<Result<MilvusV2IndexService.RebuildStats>> resp = controller.rebuild();

        assertThat(resp.getStatusCode().value()).isEqualTo(409);
        assertThat(resp.getBody().code()).isEqualTo(409);
        verify(indexService, never()).rebuildAsync();
    }

    @Test
    void rejectedSubmissionReturns503AndReleasesGuard() {
        when(indexService.tryAcquireRebuild()).thenReturn(true);
        doThrow(new RejectedExecutionException("queue full")).when(indexService).rebuildAsync();

        ResponseEntity<Result<MilvusV2IndexService.RebuildStats>> resp = controller.rebuild();

        assertThat(resp.getStatusCode().value())
                .as("队列满必须 503（系统繁忙），不能与 409（已在重建）混用")
                .isEqualTo(503);
        assertThat(resp.getBody().code()).isEqualTo(503);
        verify(indexService).releaseRebuild();
    }

    @Test
    void acceptedRebuildReturnsStartedState() {
        when(indexService.tryAcquireRebuild()).thenReturn(true);

        ResponseEntity<Result<MilvusV2IndexService.RebuildStats>> resp = controller.rebuild();

        assertThat(resp.getStatusCode().value()).isEqualTo(200);
        assertThat(resp.getBody().data().state()).isEqualTo("STARTED");
        verify(indexService).rebuildAsync();
    }

    @Test
    void statusExposesReadyFlag() {
        when(indexService.currentStatus()).thenReturn(
                new MilvusV2IndexService.RebuildStats("DONE", 10, 10, 0, 1L, 2L, null, true));

        Result<MilvusV2IndexService.RebuildStats> resp = controller.status();

        assertThat(resp.data().ready()).isTrue();
    }
}