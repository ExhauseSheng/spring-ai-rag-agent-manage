package com.example.ragagent.manage.admin.usage;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.example.ragagent.manage.admin.common.BizException;
import com.example.ragagent.manage.admin.usage.dto.UsageGroup;
import com.example.ragagent.manage.admin.usage.dto.UsageSummary;

/**
 * 用量与成本报表（A1，只读）。
 *
 * <p><b>口径</b>：金额 {@code SUM(cost_usd)}（BigDecimal，不在 Java 里用 double 累加）；
 * token 只 SUM {@code prompt/completion/cache_read}（不 SUM total_tokens）；时间按 {@code created_at}；
 * {@code partial=1} 只进「中断数」，其 token/花费仍计入 totals 与分组。</p>
 *
 * <p><b>同一实验快照</b>：totals 与分组查询在同一 {@code @Transactional(readOnly=true)} 里执行，
 * MySQL REPEATABLE READ 下看到同一快照，保证「合计 = 各组之和」（含截断后的「其他」行）。</p>
 *
 * <p><b>分组上限</b>：day ≤ 365 行（跨度校验），不截断；kb/user 用
 * {@link UsageGroupTruncator} 限 200 行，剩余合并 {@code __other__}，未知用户固定末位。</p>
 */
@Service
public class UsageService {

    private static final Logger log = LoggerFactory.getLogger(UsageService.class);
    private static final int MAX_SPAN_DAYS = 365;
    private static final int GROUP_LIMIT = UsageGroupTruncator.DEFAULT_LIMIT;
    private static final DateTimeFormatter DATE = DateTimeFormatter.ISO_LOCAL_DATE;

    private final UsageReportMapper mapper;

    public UsageService(UsageReportMapper mapper) {
        this.mapper = mapper;
    }

    @Transactional(readOnly = true)
    public UsageSummary summary(String fromText, String toText, String kbIdText,
                                String userIdText, String granularityText) {
        LocalDate from = parseDate("from", fromText);
        LocalDate to = parseDate("to", toText);
        if (from.isAfter(to)) {
            throw new BizException(400, "from 不能晚于 to");
        }
        if (ChronoUnit.DAYS.between(from, to) + 1 > MAX_SPAN_DAYS) {
            throw new BizException(400, "时间跨度不能超过 365 天（含首尾）");
        }
        Long kbId = parseId("kbId", kbIdText);
        Long userId = parseId("userId", userIdText);
        String granularity = granularityText == null || granularityText.isBlank()
                ? "day" : granularityText.trim().toLowerCase(Locale.ROOT);
        if (!"day".equals(granularity) && !"kb".equals(granularity) && !"user".equals(granularity)) {
            throw new BizException(400, "granularity 只能是 day/kb/user");
        }

        LocalDateTime fromTime = from.atStartOfDay();
        LocalDateTime toExclusive = to.plusDays(1).atStartOfDay();
        Totals totals = toTotals(mapper.totals(fromTime, toExclusive, kbId, userId));

        if ("day".equals(granularity)) {
            List<UsageGroup> groups = fillDays(from, to,
                    mapper.byDay(fromTime, toExclusive, kbId, userId));
            warnIfInconsistent(totals, groups, "day");
            return new UsageSummary(totals.questionCount(), totals.promptTokens(),
                    totals.completionTokens(), totals.cacheHitTokens(), totals.costUsd(),
                    totals.avgLatencyMs(), totals.interruptedCount(), false, groups.size(), groups);
        }

        List<Map<String, Object>> rows = "kb".equals(granularity)
                ? mapper.byKb(fromTime, toExclusive, kbId, userId)
                : mapper.byUser(fromTime, toExclusive, kbId, userId);
        List<UsageGroupTruncator.Group> aggs = new ArrayList<>(rows.size());
        for (Map<String, Object> row : rows) {
            aggs.add(toAgg(row, granularity));
        }
        boolean hasUnknown = "user".equals(granularity)
                && aggs.stream().anyMatch(group -> UsageGroupTruncator.UNKNOWN_KEY.equals(group.key()));
        UsageGroupTruncator.Truncation truncation =
                UsageGroupTruncator.truncate(aggs, hasUnknown, GROUP_LIMIT);
        List<UsageGroup> groups = truncation.rows().stream().map(UsageService::toDto).toList();
        warnIfInconsistent(totals, groups, granularity);
        return new UsageSummary(totals.questionCount(), totals.promptTokens(),
                totals.completionTokens(), totals.cacheHitTokens(), totals.costUsd(),
                totals.avgLatencyMs(), totals.interruptedCount(), truncation.truncated(),
                truncation.groupCount(), groups);
    }

    // ===== 行转换 =====

    private List<UsageGroup> fillDays(LocalDate from, LocalDate to, List<Map<String, Object>> rows) {
        Map<String, Map<String, Object>> byKey = new HashMap<>();
        for (Map<String, Object> row : rows) {
            byKey.put(asString(row.get("grp_key")), row);
        }
        List<UsageGroup> groups = new ArrayList<>();
        for (LocalDate day = from; !day.isAfter(to); day = day.plusDays(1)) {
            String key = day.toString();
            Map<String, Object> row = byKey.get(key);
            if (row == null) {
                groups.add(new UsageGroup(key, key, null, null, 0, 0, 0, 0,
                        BigDecimal.ZERO, 0.0, 0));
            } else {
                groups.add(toDto(toAgg(row, "day")));
            }
        }
        return groups;
    }

    private static UsageGroupTruncator.Group toAgg(Map<String, Object> row, String granularity) {
        String key = asString(row.get("grp_key"));
        String label = asString(row.get("grp_label"));
        if (label.isBlank()) {
            label = key;
        }
        String kbId = "kb".equals(granularity) ? key : null;
        String userId = "user".equals(granularity) && !UsageGroupTruncator.UNKNOWN_KEY.equals(key)
                ? key : null;
        return new UsageGroupTruncator.Group(key, label, kbId, userId,
                toInt(asLong(row.get("qa_count"))),
                asDouble(row.get("prompt_tokens")),
                asDouble(row.get("completion_tokens")),
                asDouble(row.get("cache_hit_tokens")),
                asBigDecimal(row.get("cost_usd")),
                asLong(row.get("latency_ms_sum")),
                toInt(asLong(row.get("interrupted_count"))));
    }

    private static UsageGroup toDto(UsageGroupTruncator.Group group) {
        return new UsageGroup(group.key(), group.label(), group.kbId(), group.userId(),
                group.questionCount(), group.promptTokens(), group.completionTokens(),
                group.cacheHitTokens(), group.costUsd(), group.avgLatencyMs(),
                group.interruptedCount());
    }

    private static Totals toTotals(Map<String, Object> row) {
        return new Totals(
                toInt(asLong(row.get("qa_count"))),
                asDouble(row.get("prompt_tokens")),
                asDouble(row.get("completion_tokens")),
                asDouble(row.get("cache_hit_tokens")),
                asBigDecimal(row.get("cost_usd")),
                asDouble(row.get("avg_latency_ms")),
                toInt(asLong(row.get("interrupted_count"))));
    }

    private static void warnIfInconsistent(Totals totals, List<UsageGroup> groups, String granularity) {
        long questions = groups.stream().mapToLong(UsageGroup::questionCount).sum();
        BigDecimal cost = groups.stream().map(UsageGroup::costUsd)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        if (questions != totals.questionCount()
                || cost.subtract(totals.costUsd()).abs().compareTo(new BigDecimal("0.000000001")) > 0) {
            log.warn("usage 报表合计与分组不一致 granularity={} totalsQuestions={} groupsQuestions={} "
                            + "totalsCost={} groupsCost={}（只读快照下不应发生，请排查）",
                    granularity, totals.questionCount(), questions, totals.costUsd(), cost);
        }
    }

    // ===== 参数校验 =====

    private static LocalDate parseDate(String name, String text) {
        if (text == null || text.isBlank()) {
            throw new BizException(400, name + " 必填（yyyy-MM-dd）");
        }
        try {
            return LocalDate.parse(text.trim(), DATE);
        } catch (DateTimeParseException e) {
            throw new BizException(400, name + " 必须是 yyyy-MM-dd");
        }
    }

    private static Long parseId(String name, String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        try {
            long value = Long.parseLong(text.trim());
            if (value <= 0) {
                throw new BizException(400, name + " 必须是正整数");
            }
            return value;
        } catch (NumberFormatException e) {
            throw new BizException(400, name + " 必须是数字");
        }
    }

    private static int toInt(long value) {
        if (value <= 0) {
            return 0;
        }
        return (int) Math.min(value, Integer.MAX_VALUE);
    }

    private static long asLong(Object value) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        if (value == null) {
            return 0L;
        }
        try {
            return Long.parseLong(String.valueOf(value));
        } catch (NumberFormatException e) {
            return 0L;
        }
    }

    private static double asDouble(Object value) {
        if (value instanceof Number number) {
            return number.doubleValue();
        }
        if (value == null) {
            return 0.0;
        }
        try {
            return Double.parseDouble(String.valueOf(value));
        } catch (NumberFormatException e) {
            return 0.0;
        }
    }

    private static BigDecimal asBigDecimal(Object value) {
        if (value instanceof BigDecimal decimal) {
            return decimal;
        }
        if (value instanceof Number number) {
            return new BigDecimal(number.toString());
        }
        if (value == null) {
            return BigDecimal.ZERO;
        }
        try {
            return new BigDecimal(String.valueOf(value));
        } catch (NumberFormatException e) {
            return BigDecimal.ZERO;
        }
    }

    private static String asString(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private record Totals(int questionCount, double promptTokens, double completionTokens,
                          double cacheHitTokens, BigDecimal costUsd, double avgLatencyMs,
                          int interruptedCount) {
    }
}