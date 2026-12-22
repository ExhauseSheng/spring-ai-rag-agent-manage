package com.example.ragagent.manage.admin.retrieval;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import com.example.ragagent.manage.admin.gpu.EmbeddingEvictor;
import com.example.ragagent.manage.admin.gpu.GpuBudgetGuard;
import com.example.ragagent.manage.admin.gpu.GpuProbeSource;
import com.example.ragagent.manage.admin.gpu.GpuProperties;
import com.example.ragagent.manage.admin.gpu.GpuSnapshot;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

/**
 * P1.2-S41：在线 rerank 的显卡门禁。
 *
 * <p>CPU / 显存不足 / 探测未就绪 → 不调 sidecar，直接原序；app.gpu.enabled=false 时
 * 完全回到 S41 之前的旧行为；看门狗只在首次准入与每 N 次请求抽样。</p>
 */
class RerankServiceGpuGateTest {

    private RetrievalProperties retrieval;
    private GpuProperties gpu;
    private AtomicReference<GpuSnapshot> snapshot;
    private AtomicInteger refreshCount;
    private RerankClient client;
    private RerankService service;

    @BeforeEach
    void setUp() {
        retrieval = new RetrievalProperties();
        retrieval.getRerank().setEnabled(true);
        gpu = new GpuProperties();
        snapshot = new AtomicReference<>(cuda(4858));
        refreshCount = new AtomicInteger();
        GpuProbeSource probe = new GpuProbeSource() {
            @Override
            public GpuSnapshot snapshot() {
                return snapshot.get();
            }

            @Override
            public void refreshAsync() {
                refreshCount.incrementAndGet();
            }
        };
        GpuBudgetGuard guard = new GpuBudgetGuard(gpu, probe, mock(EmbeddingEvictor.class));
        client = mock(RerankClient.class);
        service = new RerankService(retrieval, client, guard, gpu);
    }

    private static GpuSnapshot cuda(int freeMib) {
        return new GpuSnapshot(true, 1L, true, "cuda", "fp32", true, freeMib, null, false, "ok");
    }

    private static GpuSnapshot cpu() {
        return new GpuSnapshot(true, 1L, true, "cpu", "fp32", true, 4858, null, false, "ok");
    }

    @Test
    void cudaWithEnoughVramRunsRerank() throws Exception {
        when(client.score(anyString(), anyList())).thenReturn(List.of(9.0, 1.0));

        RerankService.RerankResult r = service.rerank("问题", List.of("a", "b"));

        assertThat(r.applied()).isTrue();
        assertThat(service.isEnabled()).isTrue();
        verify(client).score("问题", List.of("a", "b"));
    }

    @Test
    void cpuSidecarRefusesWithoutCallingSidecar() throws Exception {
        snapshot.set(cpu());

        RerankService.RerankResult r = service.rerank("问题", List.of("a", "b"));

        assertThat(r.applied()).isFalse();
        assertThat(r.order()).containsExactly(0, 1);
        assertThat(r.scores()).isNull();
        verify(client, never()).score(anyString(), anyList());
        // 调用方（RecallService）据此回落浅池，避免「无 rerank 的深池」召回退化
        assertThat(service.isCircuitOpen()).isTrue();
        assertThat(service.isEnabled()).isFalse();
    }

    @Test
    void insufficientVramRefusesWithoutCallingSidecar() throws Exception {
        // embedding 常驻后实测只剩 1750 MiB
        snapshot.set(cuda(1750));

        RerankService.RerankResult r = service.rerank("问题", List.of("a", "b"));

        assertThat(r.applied()).isFalse();
        verify(client, never()).score(anyString(), anyList());
    }

    @Test
    void sidecarUnreachableRefuses() throws Exception {
        snapshot.set(new GpuSnapshot(true, 1L, false, "unknown", null, null, null, 4858, false,
                "ConnectException"));

        RerankService.RerankResult r = service.rerank("问题", List.of("a", "b"));

        assertThat(r.applied()).isFalse();
        verify(client, never()).score(anyString(), anyList());
    }

    @Test
    void perKbOverrideTrueIsStillRefusedOnCpu() throws Exception {
        snapshot.set(cpu());

        RerankService.RerankResult r = service.rerank("问题", List.of("a", "b"), Boolean.TRUE);

        assertThat(r.applied()).isFalse();
        verify(client, never()).score(anyString(), anyList());
    }

    @Test
    void gpuDisabledRestoresLegacyBehaviorEvenOnCpuSidecar() throws Exception {
        gpu.setEnabled(false);
        snapshot.set(cpu());
        when(client.score(anyString(), anyList())).thenReturn(List.of(1.0, 9.0));

        RerankService.RerankResult r = service.rerank("问题", List.of("a", "b"));

        assertThat(r.applied()).isTrue();
        assertThat(r.order()).containsExactly(1, 0);
        assertThat(service.isEnabled()).isTrue();
        assertThat(service.isCircuitOpen()).isFalse();
        verify(client).score("问题", List.of("a", "b"));
    }

    @Test
    void watchdogRefreshesOnFirstAdmissionAndEveryTwentyRequests() throws Exception {
        when(client.score(anyString(), anyList())).thenReturn(List.of(1.0, 2.0));

        for (int i = 0; i < 25; i++) {
            assertThat(service.rerank("问题", List.of("a", "b")).applied()).isTrue();
        }

        // 第 1 次（首次准入）与第 20 次（抽样）各触发一次后台刷新
        verify(client, times(25)).score(anyString(), anyList());
        assertThat(refreshCount.get()).isEqualTo(2);
    }

    @Test
    void deviceRefusalWarnsEvenWhenCallerSkipsRerank() {
        // RecallService 先看 isCircuitOpen()：设备不可用时直接回落浅池、不会进入 rerank()。
        // 若告警只写在 rerank() 里，线上拒绝生效将完全静默（S41 真机验收发现的缺口）。
        snapshot.set(cpu());
        Logger logger = (Logger) LoggerFactory.getLogger(GpuBudgetGuard.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            for (int i = 0; i < 5; i++) {
                assertThat(service.isCircuitOpen()).isTrue();
                assertThat(service.isEnabled()).isFalse();
            }
        } finally {
            logger.detachAppender(appender);
        }

        List<ILoggingEvent> warns = appender.list.stream()
                .filter(e -> e.getLevel() == Level.WARN).toList();
        assertThat(warns).hasSize(1);
        assertThat(warns.get(0).getFormattedMessage()).contains("reason=sidecar_device_cpu");
    }

    @Test
    void refusalWarnIsThrottledToOncePerMinute() throws Exception {
        snapshot.set(cpu());
        Logger logger = (Logger) LoggerFactory.getLogger(GpuBudgetGuard.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            for (int i = 0; i < 5; i++) {
                service.rerank("问题", List.of("a", "b"));
            }
        } finally {
            logger.detachAppender(appender);
        }

        List<ILoggingEvent> warns = appender.list.stream()
                .filter(e -> e.getLevel() == Level.WARN).toList();
        assertThat(warns).hasSize(1);
        assertThat(warns.get(0).getFormattedMessage())
                .contains("reason=sidecar_device_cpu")
                .contains("device=cpu")
                .contains("freeMib=4858")
                .contains("threshold=3400");
    }
}