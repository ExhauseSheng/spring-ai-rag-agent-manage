package com.example.ragagent.manage.admin.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;

import com.example.ragagent.manage.admin.chat.entity.QaUsage;

/**
 * P1.1 G11b 单测：峰/谷判定、hit/miss 分档成本、usage 抽取、落库字段。
 */
class QaUsageServiceTest {

    private QaUsageService newService(QaUsageMapper mapper) {
        return new QaUsageService(mapper, new QaPricingProperties(), "deepseek");
    }

    /** 显式 DeepSeek 目录价（与默认值一致，保留以便口径自明）。 */
    private QaUsageService newDeepSeekService(QaUsageMapper mapper) {
        QaPricingProperties props = new QaPricingProperties();
        props.setInputMissUsdPerMillion(0.15);
        props.setInputHitUsdPerMillion(0.003);
        props.setOutputUsdPerMillion(0.6);
        props.setPeakMultiplier(2.0);
        props.setDefaultModel("deepseek-chat");
        return new QaUsageService(mapper, props, "deepseek");
    }

    /** 千帆口径（切 provider 时需覆盖的 5 项）：输入 1 元/输出 4 元每百万，按 7.2 折 USD。 */
    private QaUsageService newQianfanService(QaUsageMapper mapper) {
        QaPricingProperties props = new QaPricingProperties();
        props.setInputMissUsdPerMillion(0.1389);
        props.setInputHitUsdPerMillion(0.1389);
        props.setOutputUsdPerMillion(0.5556);
        props.setPeakMultiplier(1.0);
        props.setDefaultModel("deepseek-v4.1-flash-1214");
        return new QaUsageService(mapper, props, "qianfan");
    }

    @Test
    void offpeakCostSplitsHitAndMiss() {
        QaUsageService svc = newDeepSeekService(mock(QaUsageMapper.class));
        // 2026-12-17 是周四；UTC 12:00 为谷时
        QaUsageService.Cost cost = svc.computeCost("deepseek-flash",
                1000, 100, 700, LocalDateTime.of(2026, 12, 17, 12, 0));
        assertThat(cost.phase()).isEqualTo("OFFPEAK");
        assertThat(cost.cacheHitTokens()).isEqualTo(700);
        assertThat(cost.cacheMissTokens()).isEqualTo(300);
        // 700*0.003 + 300*0.15 + 100*0.6 = 2.1 + 45 + 60 = 107.1 (per 1M) = 0.0001071
        assertThat(cost.costUsd()).isEqualByComparingTo(new BigDecimal("0.00010710"));
    }

    @Test
    void peakCostIsDoubled() {
        QaUsageService svc = newDeepSeekService(mock(QaUsageMapper.class));
        // 周四 UTC 07:00 属峰时
        QaUsageService.Cost cost = svc.computeCost("deepseek-chat",
                1000, 100, 700, LocalDateTime.of(2026, 12, 17, 7, 0));
        assertThat(cost.phase()).isEqualTo("PEAK");
        assertThat(cost.costUsd()).isEqualByComparingTo(new BigDecimal("0.00021420"));
    }

    @Test
    void peakBoundariesAndWeekend() {
        // 周一 01:00 峰；04:00 谷；06:00 峰；10:00 谷
        assertThat(QaUsageService.isPeak(LocalDateTime.of(2026, 12, 14, 1, 0))).isTrue();
        assertThat(QaUsageService.isPeak(LocalDateTime.of(2026, 12, 14, 4, 0))).isFalse();
        assertThat(QaUsageService.isPeak(LocalDateTime.of(2026, 12, 14, 6, 0))).isTrue();
        assertThat(QaUsageService.isPeak(LocalDateTime.of(2026, 12, 14, 9, 59))).isTrue();
        assertThat(QaUsageService.isPeak(LocalDateTime.of(2026, 12, 14, 10, 0))).isFalse();
        // 周六 07:00 仍为谷时
        assertThat(QaUsageService.isPeak(LocalDateTime.of(2026, 12, 19, 7, 0))).isFalse();
        // 周日 02:00 仍为谷时
        assertThat(QaUsageService.isPeak(LocalDateTime.of(2026, 12, 20, 2, 0))).isFalse();
    }

    @Test
    void localModelHasZeroCost() {
        QaUsageService svc = newService(mock(QaUsageMapper.class));
        QaUsageService.Cost cost = svc.computeCost("qwen3:8b", 1000, 100, 0,
                LocalDateTime.of(2026, 12, 17, 7, 0));
        assertThat(cost.costUsd()).isEqualByComparingTo(BigDecimal.ZERO);
        assertThat(cost.phase()).isEqualTo("PEAK");
    }

    @Test
    void extractUsageReadsPromptCompletionAndCacheRead() {
        QaUsageService svc = newService(mock(QaUsageMapper.class));
        DefaultUsage usage = new DefaultUsage(1000, 100, 1100, null, 896L, 0L);
        ChatResponseMetadata md = ChatResponseMetadata.builder()
                .model("deepseek-flash").usage(usage).build();
        ChatResponse cr = new ChatResponse(
                List.of(new Generation(new AssistantMessage("hi"))), md);
        ChatClientResponse resp = ChatClientResponse.builder().chatResponse(cr).build();

        QaUsageService.UsageSnapshot snap = svc.extract(resp);
        assertThat(snap).isNotNull();
        assertThat(snap.promptTokens()).isEqualTo(1000);
        assertThat(snap.completionTokens()).isEqualTo(100);
        assertThat(snap.totalTokens()).isEqualTo(1100);
        assertThat(snap.cacheReadTokens()).isEqualTo(896);
        assertThat(snap.model()).isEqualTo("deepseek-flash");
    }

    @Test
    void defaultPricingIsDeepSeekOfficial() {
        // S47：默认厂商回退 DeepSeek 官方，默认计价必须是 0.15/0.003/0.6/2.0/deepseek-chat
        QaPricingProperties props = new QaPricingProperties();
        assertThat(props.getInputMissUsdPerMillion()).isEqualTo(0.15);
        assertThat(props.getInputHitUsdPerMillion()).isEqualTo(0.003);
        assertThat(props.getOutputUsdPerMillion()).isEqualTo(0.6);
        assertThat(props.getPeakMultiplier()).isEqualTo(2.0);
        assertThat(props.getDefaultModel()).isEqualTo("deepseek-chat");
    }

    @Test
    void qianfanOverridePricingChargesPromptAndCompletionWithoutPeak() {
        // 千帆口径（覆盖 5 项后）：prompt 0.1389 / output 0.5556 USD per 1M，无峰谷翻倍
        QaUsageService svc = newQianfanService(mock(QaUsageMapper.class));
        QaUsageService.Cost cost = svc.computeCost("deepseek-v4.1-flash-1214",
                1000, 100, 0, LocalDateTime.of(2026, 12, 17, 7, 0)); // 周四 07:00
        assertThat(cost.phase()).isEqualTo("PEAK");
        // 1000*0.1389 + 100*0.5556 = 138.9 + 55.56 = 194.46 per 1M = 0.00019446；×1.0
        assertThat(cost.costUsd()).isEqualByComparingTo(new BigDecimal("0.00019446"));
    }

    @Test
    void recordInsertsRowWithCostAndPartialFlag() {
        QaUsageMapper mapper = mock(QaUsageMapper.class);
        when(mapper.insert(any(QaUsage.class))).thenReturn(1);
        QaUsageService svc = newDeepSeekService(mapper);
        QaUsageService.UsageSnapshot snap = new QaUsageService.UsageSnapshot(
                1000, 100, 1100, 700, 0, "deepseek-flash");

        QaUsageService.Cost cost = svc.record(2L, "chat-1-2", 1L, snap, 345L, true,
                LocalDateTime.of(2026, 12, 17, 7, 0));

        assertThat(cost.phase()).isEqualTo("PEAK");
        ArgumentCaptor<QaUsage> captor = ArgumentCaptor.forClass(QaUsage.class);
        verify(mapper).insert(captor.capture());
        QaUsage row = captor.getValue();
        assertThat(row.getKbId()).isEqualTo(2L);
        assertThat(row.getSessionId()).isEqualTo("chat-1-2");
        assertThat(row.getUserId()).isEqualTo(1L);
        assertThat(row.getModel()).isEqualTo("deepseek-flash");
        assertThat(row.getPromptTokens()).isEqualTo(1000);
        assertThat(row.getCompletionTokens()).isEqualTo(100);
        assertThat(row.getCacheReadTokens()).isEqualTo(700);
        assertThat(row.getCostUsd()).isEqualByComparingTo(new BigDecimal("0.00021420"));
        assertThat(row.getPricingPhase()).isEqualTo("PEAK");
        assertThat(row.getLatencyMs()).isEqualTo(345L);
        assertThat(row.getPartial()).isEqualTo(1);
    }

    @Test
    void mergedUsageAddsTokensAndPricesEachPhaseSeparately() {
        QaUsageMapper mapper = mock(QaUsageMapper.class);
        when(mapper.insert(any(QaUsage.class))).thenReturn(1);
        QaUsageService svc = newDeepSeekService(mapper);
        QaUsageService.UsageSnapshot stage1 = new QaUsageService.UsageSnapshot(
                1000, 100, 1100, 500, 0, "deepseek-flash");
        QaUsageService.UsageSnapshot stage2 = new QaUsageService.UsageSnapshot(
                2000, 200, 2200, 1000, 0, "deepseek-flash");
        LocalDateTime stage1Peak = LocalDateTime.of(2026, 12, 17, 2, 0);   // 周四峰时
        LocalDateTime nowOffpeak = LocalDateTime.of(2026, 12, 17, 12, 0); // 周四谷时

        QaUsageService.UsageRecord record = svc.recordMergedWithId(2L, "chat-1-2", 1L, stage1,
                stage1Peak, stage2, 345L, false, nowOffpeak);

        // 阶段1 峰时 0.000273 + 阶段2 谷时 0.000273；token 逐项相加
        assertThat(record.cost().costUsd()).isEqualByComparingTo(new BigDecimal("0.00054600"));
        assertThat(record.cost().phase()).isEqualTo("OFFPEAK");
        ArgumentCaptor<QaUsage> captor = ArgumentCaptor.forClass(QaUsage.class);
        verify(mapper).insert(captor.capture());
        QaUsage row = captor.getValue();
        assertThat(row.getPromptTokens()).isEqualTo(3000);
        assertThat(row.getCompletionTokens()).isEqualTo(300);
        assertThat(row.getTotalTokens()).isEqualTo(3300);
        assertThat(row.getCacheReadTokens()).isEqualTo(1500);
        assertThat(row.getPricingPhase()).isEqualTo("OFFPEAK");
        assertThat(row.getModel()).isEqualTo("deepseek-flash");

        QaUsageMapper second = mock(QaUsageMapper.class);
        when(second.insert(any(QaUsage.class))).thenReturn(1);
        QaUsageService svc2 = newDeepSeekService(second);
        QaUsageService.UsageRecord onlyStage2 = svc2.recordMergedWithId(2L, "s", 1L, null,
                null, stage2, 10L, false, nowOffpeak);
        ArgumentCaptor<QaUsage> captor2 = ArgumentCaptor.forClass(QaUsage.class);
        verify(second).insert(captor2.capture());
        // Stage1 usage 缺失：不虚增、不估算，只记 Stage2
        assertThat(captor2.getValue().getPromptTokens()).isEqualTo(2000);
        assertThat(onlyStage2.cost().costUsd())
                .isEqualByComparingTo(new BigDecimal("0.00027300"));
    }
}