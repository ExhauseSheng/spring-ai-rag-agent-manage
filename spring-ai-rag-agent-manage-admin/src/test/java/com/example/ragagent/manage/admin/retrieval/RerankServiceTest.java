package com.example.ragagent.manage.admin.retrieval;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.example.ragagent.manage.admin.gpu.EmbeddingEvictor;
import com.example.ragagent.manage.admin.gpu.GpuBudgetGuard;
import com.example.ragagent.manage.admin.gpu.GpuProbeSource;
import com.example.ragagent.manage.admin.gpu.GpuProperties;
import com.example.ragagent.manage.admin.gpu.GpuSnapshot;

/**
 * P1.1 G2 单测：rerank 重排正确性、超时/非 200 降级原序、熔断计数、enabled=false 与空候选不发请求。
 */
class RerankServiceTest {

    private RerankClient client;
    private RetrievalProperties props;
    private RerankService service;

    @BeforeEach
    void setUp() {
        client = mock(RerankClient.class);
        props = new RetrievalProperties();
        // 产品默认 rerank.enabled=false（experimental）；本类用例显式开启验证重排/降级/熔断
        props.getRerank().setEnabled(true);
        // 本类聚焦 rerank 编排本身：gpu.enabled=false 旁路 S41 显卡门禁（该门禁见 RerankServiceGpuGateTest）
        GpuProperties gpuProps = new GpuProperties();
        gpuProps.setEnabled(false);
        GpuProbeSource probe = new GpuProbeSource() {
            @Override
            public GpuSnapshot snapshot() {
                return GpuSnapshot.unknown();
            }

            @Override
            public void refreshAsync() {
            }
        };
        GpuBudgetGuard guard = new GpuBudgetGuard(gpuProps, probe, mock(EmbeddingEvictor.class));
        service = new RerankService(props, client, guard, gpuProps);
    }

    @Test
    void higherScoreDocumentsRankedFirst() throws Exception {
        // 输入 [doc0, doc1, doc2]，分数 [0.1, 9.0, 3.0] → 顺序应为 1,2,0，分数对齐
        when(client.score("问题", List.of("a", "b", "c"))).thenReturn(List.of(0.1, 9.0, 3.0));

        RerankService.RerankResult r = service.rerank("问题", List.of("a", "b", "c"));

        assertThat(r.applied()).isTrue();
        assertThat(r.order()).containsExactly(1, 2, 0);
        assertThat(r.scores()).containsExactly(9.0, 3.0, 0.1);
    }

    @Test
    void enabledOverrideTrueRunsEvenWhenGlobalDisabled() throws Exception {
        props.getRerank().setEnabled(false);
        when(client.score("问题", List.of("a", "b"))).thenReturn(List.of(1.0, 2.0));

        RerankService.RerankResult r = service.rerank("问题", List.of("a", "b"), Boolean.TRUE);

        assertThat(r.applied()).isTrue();
        assertThat(r.order()).containsExactly(1, 0);
    }

    @Test
    void enabledOverrideFalseSkipsEvenWhenGlobalEnabled() throws Exception {
        when(client.score(anyString(), anyList())).thenReturn(List.of(9.0, 1.0));

        RerankService.RerankResult r = service.rerank("问题", List.of("a", "b"), Boolean.FALSE);

        assertThat(r.applied()).isFalse();
        assertThat(r.order()).containsExactly(0, 1);
        verify(client, never()).score(anyString(), anyList());
    }

    @Test
    void nullOverrideBehavesExactlyLikeGlobalEnabled() throws Exception {
        when(client.score("问题", List.of("a", "b"))).thenReturn(List.of(1.0, 2.0));

        RerankService.RerankResult implicit = service.rerank("问题", List.of("a", "b"));
        RerankService.RerankResult explicitNull = service.rerank("问题", List.of("a", "b"), null);

        assertThat(explicitNull.applied()).isEqualTo(implicit.applied());
        assertThat(explicitNull.order()).isEqualTo(implicit.order());
        assertThat(explicitNull.scores()).isEqualTo(implicit.scores());
    }

    @Test
    void timeoutOrErrorFallsBackToOriginalOrder() throws Exception {
        when(client.score(anyString(), anyList()))
                .thenThrow(new java.net.http.HttpTimeoutException("timeout"));

        RerankService.RerankResult r = service.rerank("问题", List.of("a", "b"));

        assertThat(r.applied()).isFalse();
        assertThat(r.order()).containsExactly(0, 1);
        assertThat(r.scores()).isNull();
    }

    @Test
    void non200ResponseFallsBack() throws Exception {
        // HttpRerankClient 对非 200 抛 IllegalStateException（这里用等价的运行时异常验证降级）
        when(client.score(anyString(), anyList()))
                .thenThrow(new IllegalStateException("rerank sidecar HTTP 500"));

        RerankService.RerankResult r = service.rerank("问题", List.of("a"));

        assertThat(r.applied()).isFalse();
        assertThat(r.order()).containsExactly(0);
    }

    @Test
    void mismatchedScoreCountFallsBack() throws Exception {
        when(client.score(anyString(), anyList())).thenReturn(List.of(1.0));

        RerankService.RerankResult r = service.rerank("问题", List.of("a", "b"));

        assertThat(r.applied()).isFalse();
        assertThat(r.order()).containsExactly(0, 1);
    }

    @Test
    void circuitOpensAfterConfiguredFailuresAndSkipsClient() throws Exception {
        props.getRerank().setCircuitFailureThreshold(3);
        props.getRerank().setCircuitOpenMs(60_000);
        when(client.score(anyString(), anyList())).thenThrow(new RuntimeException("down"));

        for (int i = 0; i < 3; i++) {
            RerankService.RerankResult r = service.rerank("问题", List.of("a"));
            assertThat(r.applied()).isFalse();
        }
        // 第 4 次：熔断已打开 → 不再调用 client，直接原序
        RerankService.RerankResult afterOpen = service.rerank("问题", List.of("a"));

        assertThat(afterOpen.applied()).isFalse();
        assertThat(afterOpen.order()).containsExactly(0);
        verify(client, times(3)).score(anyString(), anyList());
    }

    @Test
    void isCircuitOpenReflectsBreakerState() throws Exception {
        props.getRerank().setCircuitFailureThreshold(2);
        props.getRerank().setCircuitOpenMs(60_000);
        when(client.score(anyString(), anyList())).thenThrow(new RuntimeException("down"));

        assertThat(service.isCircuitOpen()).isFalse();
        service.rerank("问题", List.of("a"));
        assertThat(service.isCircuitOpen()).isFalse();
        service.rerank("问题", List.of("a"));
        // 达到阈值后熔断打开 → 调用方据此回落浅池
        assertThat(service.isCircuitOpen()).isTrue();
    }

    @Test
    void disabledMakesNoHttpCall() throws Exception {
        props.getRerank().setEnabled(false);

        RerankService.RerankResult r = service.rerank("问题", List.of("a", "b"));

        assertThat(r.applied()).isFalse();
        assertThat(r.order()).containsExactly(0, 1);
        verify(client, never()).score(anyString(), anyList());
        assertThat(service.isEnabled()).isFalse();
    }

    @Test
    void emptyCandidatesMakeNoHttpCall() throws Exception {
        RerankService.RerankResult r = service.rerank("问题", List.of());

        assertThat(r.applied()).isFalse();
        assertThat(r.order()).isEmpty();
        verify(client, never()).score(any(), anyList());
    }

    @Test
    void successResetsFailureCounter() throws Exception {
        props.getRerank().setCircuitFailureThreshold(3);
        when(client.score(anyString(), anyList()))
                .thenThrow(new RuntimeException("down"))
                .thenThrow(new RuntimeException("down"))
                .thenReturn(List.of(1.0));

        service.rerank("问题", List.of("a"));   // fail 1
        service.rerank("问题", List.of("a"));   // fail 2
        RerankService.RerankResult ok = service.rerank("问题", List.of("a")); // success → counter 0

        assertThat(ok.applied()).isTrue();
        // 成功后再次失败只从 1 开始计数，不会立刻熔断
        when(client.score(anyString(), anyList())).thenThrow(new RuntimeException("down"));
        service.rerank("问题", List.of("a"));
        verify(client, times(4)).score(anyString(), anyList());
    }
}