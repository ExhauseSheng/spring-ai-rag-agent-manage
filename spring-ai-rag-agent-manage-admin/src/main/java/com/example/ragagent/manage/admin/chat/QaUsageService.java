package com.example.ragagent.manage.admin.chat;

import java.lang.reflect.Method;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.DayOfWeek;
import java.time.LocalDateTime;
import java.time.ZoneOffset;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.stereotype.Service;

import com.example.ragagent.manage.admin.chat.entity.QaUsage;

/**
 * 问答 token 用量记录与成本计算（P1.1 G11b；V7 qa_usage）。
 *
 * <p>定价：DeepSeek <code>deepseek-flash</code> 谷时 input miss $0.15/M、hit $0.003/M、
 * output $0.6/M；峰时 ×2（UTC 周一至周五 01:00–04:00、06:00–10:00，其余含周末为谷时）。
 * 成本 = hit*hitPrice + miss*missPrice + completion*outPrice；非 DeepSeek 模型（本地 Ollama）成本 0。</p>
 *
 * <p>写入失败不影响问答（catch + error 日志）。</p>
 */
@Service
public class QaUsageService {

    private static final Logger log = LoggerFactory.getLogger(QaUsageService.class);
    private static final BigDecimal ONE_MILLION = BigDecimal.valueOf(1_000_000);

    private final QaUsageMapper mapper;
    private final QaPricingProperties pricing;
    private final String provider;

    public QaUsageService(QaUsageMapper mapper, QaPricingProperties pricing,
                          @org.springframework.beans.factory.annotation.Value("${app.llm.provider:deepseek}") String provider) {
        this.mapper = mapper;
        this.pricing = pricing;
        this.provider = provider == null ? "deepseek" : provider.trim().toLowerCase(java.util.Locale.ROOT);
    }

    /** 元数据缺模型名时的兜底：本地 Ollama 记 qwen3:8b（不计价），其它（千帆/DeepSeek）记配置的默认模型。 */
    private String fallbackModel() {
        return "ollama".equals(provider) ? "qwen3:8b" : pricing.getDefaultModel();
    }

    /** 从模型响应元数据抽取的用量快照。 */
    public record UsageSnapshot(long promptTokens, long completionTokens, long totalTokens,
                                long cacheReadTokens, long cacheWriteTokens, String model) {
    }

    /** 成本计算结果（同时用于 done 事件摘要与落库）。 */
    public record Cost(int cacheHitTokens, int cacheMissTokens, BigDecimal costUsd, String phase) {
    }

    /** 落库结果：成本 + 行 id（G11a：问答 trace 用它回填 usage_id）。 */
    public record UsageRecord(Cost cost, Long id) {
    }

    /** 峰时判定：UTC 周一至周五 01:00–04:00 与 06:00–10:00。 */
    public static boolean isPeak(LocalDateTime utc) {
        DayOfWeek d = utc.getDayOfWeek();
        if (d == DayOfWeek.SATURDAY || d == DayOfWeek.SUNDAY) {
            return false;
        }
        int h = utc.getHour();
        return (h >= 1 && h < 4) || (h >= 6 && h < 10);
    }

    /**
     * 计算成本（按 hit/miss 分档）。非 deepseek 模型成本 0。
     */
    public Cost computeCost(String model, long promptTokens, long completionTokens,
                           long cacheReadTokens, LocalDateTime utcNow) {
        String phase = isPeak(utcNow) ? "PEAK" : "OFFPEAK";
        long hit = Math.max(0, Math.min(cacheReadTokens, promptTokens));
        long miss = Math.max(0, promptTokens - hit);
        if (model == null || !model.toLowerCase().startsWith("deepseek")) {
            return new Cost((int) hit, (int) miss, BigDecimal.ZERO.setScale(8, RoundingMode.HALF_UP), phase);
        }
        double multiplier = "PEAK".equals(phase) ? pricing.getPeakMultiplier() : 1.0;
        BigDecimal usd = BigDecimal.valueOf(hit).multiply(BigDecimal.valueOf(pricing.getInputHitUsdPerMillion()))
                .add(BigDecimal.valueOf(miss).multiply(BigDecimal.valueOf(pricing.getInputMissUsdPerMillion())))
                .add(BigDecimal.valueOf(completionTokens).multiply(BigDecimal.valueOf(pricing.getOutputUsdPerMillion())))
                .divide(ONE_MILLION, 12, RoundingMode.HALF_UP)
                .multiply(BigDecimal.valueOf(multiplier))
                .setScale(8, RoundingMode.HALF_UP);
        return new Cost((int) hit, (int) miss, usd, phase);
    }

    /**
     * 从 ChatClientResponse 抽取用量与模型名；无 metadata/usage 时返回 null。
     * cacheRead 先取 {@link Usage#getCacheReadInputTokens()}；DeepSeek 2.1.0 未映射时回退读 native usage 的 cachedTokens。
     */
    public UsageSnapshot extract(ChatClientResponse resp) {
        if (resp == null || resp.chatResponse() == null || resp.chatResponse().getMetadata() == null) {
            return null;
        }
        ChatResponseMetadata md = resp.chatResponse().getMetadata();
        Usage usage = md.getUsage();
        if (usage == null) {
            return null;
        }
        int prompt = usage.getPromptTokens() == null ? 0 : usage.getPromptTokens();
        int completion = usage.getCompletionTokens() == null ? 0 : usage.getCompletionTokens();
        int total = usage.getTotalTokens() == null ? prompt + completion : usage.getTotalTokens();
        long cacheRead = usage.getCacheReadInputTokens() == null ? 0L : usage.getCacheReadInputTokens();
        if (usage.getCacheReadInputTokens() == null) {
            cacheRead = nativeCachedTokens(usage.getNativeUsage());
        }
        long cacheWrite = usage.getCacheWriteInputTokens() == null ? 0L : usage.getCacheWriteInputTokens();
        String model = md.getModel() == null || md.getModel().isBlank() ? fallbackModel() : md.getModel();
        return new UsageSnapshot(prompt, completion, total, cacheRead, cacheWrite, model);
    }

    /** native usage（如 DeepSeekApi.Usage）里 promptTokensDetails.cachedTokens() 的反射兜底。 */
    private static long nativeCachedTokens(Object nativeUsage) {
        if (nativeUsage == null) {
            return 0L;
        }
        try {
            Method detailsMethod = nativeUsage.getClass().getMethod("promptTokensDetails");
            Object details = detailsMethod.invoke(nativeUsage);
            if (details == null) {
                return 0L;
            }
            Method cachedMethod = details.getClass().getMethod("cachedTokens");
            Object cached = cachedMethod.invoke(details);
            if (cached instanceof Number n) {
                return n.longValue();
            }
        } catch (Exception ignored) {
            // 非 DeepSeek native usage 或结构不同 → 视为无 cache 命中
        }
        return 0L;
    }

    /**
     * 落库一条用量记录（成本按当前 UTC 时间判定峰/谷）。写入失败只记日志，不影响问答。
     */
    public Cost record(Long kbId, String sessionId, Long userId, UsageSnapshot snapshot,
                       long latencyMs, boolean partial, LocalDateTime utcNow) {
        return recordWithId(kbId, sessionId, userId, snapshot, latencyMs, partial, utcNow).cost();
    }

    /** 与 {@link #record} 相同，但额外返回落库行 id（失败时 id=null）。 */
    public UsageRecord recordWithId(Long kbId, String sessionId, Long userId, UsageSnapshot snapshot,
                                    long latencyMs, boolean partial, LocalDateTime utcNow) {
        UsageSnapshot s = snapshot == null
                ? new UsageSnapshot(0, 0, 0, 0, 0, fallbackModel()) : snapshot;
        Cost cost = computeCost(s.model(), s.promptTokens(), s.completionTokens(), s.cacheReadTokens(), utcNow);
        try {
            QaUsage row = new QaUsage();
            row.setKbId(kbId);
            row.setSessionId(sessionId);
            row.setUserId(userId);
            row.setModel(s.model() == null || s.model().isBlank() ? fallbackModel() : s.model());
            row.setPromptTokens((int) s.promptTokens());
            row.setCompletionTokens((int) s.completionTokens());
            row.setTotalTokens((int) s.totalTokens());
            row.setCacheReadTokens(cost.cacheHitTokens());
            row.setCacheWriteTokens((int) s.cacheWriteTokens());
            row.setCostUsd(cost.costUsd());
            row.setPricingPhase(cost.phase());
            row.setLatencyMs(Math.max(0, latencyMs));
            row.setPartial(partial ? 1 : 0);
            mapper.insert(row);
            return new UsageRecord(cost, row.getId());
        } catch (Exception e) {
            log.error("qa_usage 写入失败 kbId={} sessionId={} userId={} model={}",
                    kbId, sessionId, userId, s.model(), e);
            return new UsageRecord(cost, null);
        }
    }

    /**
     * 工具路径合并落库（设计 §5.4）：Stage1/Stage2 token **逐项相加**；成本按各自 phase 分档算价后相加；
     * 行级 pricing_phase/model 取 Stage2；Stage1 usage 缺失时只记 Stage2（不虚增、不估算）。
     */
    public UsageRecord recordMergedWithId(Long kbId, String sessionId, Long userId,
                                          UsageSnapshot stage1, LocalDateTime stage1Utc,
                                          UsageSnapshot stage2, long latencyMs,
                                          boolean partial, LocalDateTime utcNow) {
        if (stage1 == null) {
            return recordWithId(kbId, sessionId, userId, stage2, latencyMs, partial, utcNow);
        }
        UsageSnapshot s2 = stage2 == null
                ? new UsageSnapshot(0, 0, 0, 0, 0, fallbackModel()) : stage2;
        Cost c2 = computeCost(s2.model(), s2.promptTokens(), s2.completionTokens(),
                s2.cacheReadTokens(), utcNow);
        Cost c1 = computeCost(stage1.model(), stage1.promptTokens(), stage1.completionTokens(),
                stage1.cacheReadTokens(), stage1Utc == null ? utcNow : stage1Utc);
        Cost merged = new Cost(c1.cacheHitTokens() + c2.cacheHitTokens(),
                c1.cacheMissTokens() + c2.cacheMissTokens(),
                c1.costUsd().add(c2.costUsd()), c2.phase());
        try {
            QaUsage row = new QaUsage();
            row.setKbId(kbId);
            row.setSessionId(sessionId);
            row.setUserId(userId);
            row.setModel(s2.model() == null || s2.model().isBlank() ? fallbackModel() : s2.model());
            row.setPromptTokens((int) Math.min(Integer.MAX_VALUE,
                    stage1.promptTokens() + s2.promptTokens()));
            row.setCompletionTokens((int) Math.min(Integer.MAX_VALUE,
                    stage1.completionTokens() + s2.completionTokens()));
            row.setTotalTokens((int) Math.min(Integer.MAX_VALUE,
                    stage1.totalTokens() + s2.totalTokens()));
            row.setCacheReadTokens(merged.cacheHitTokens());
            row.setCacheWriteTokens((int) Math.min(Integer.MAX_VALUE,
                    stage1.cacheWriteTokens() + s2.cacheWriteTokens()));
            row.setCostUsd(merged.costUsd());
            row.setPricingPhase(merged.phase());
            row.setLatencyMs(Math.max(0, latencyMs));
            row.setPartial(partial ? 1 : 0);
            mapper.insert(row);
            return new UsageRecord(merged, row.getId());
        } catch (Exception e) {
            log.error("qa_usage(工具合并) 写入失败 kbId={} sessionId={} userId={}",
                    kbId, sessionId, userId, e);
            return new UsageRecord(merged, null);
        }
    }

    /** 当前 UTC 时间（便于统一时区语义）。 */
    public static LocalDateTime utcNow() {
        return LocalDateTime.now(ZoneOffset.UTC);
    }
}