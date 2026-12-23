package com.example.ragagent.manage.admin.usage;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * 分组截断纯函数（A1）：无 DB / Spring 依赖，6 组单测逐数字锁定。
 *
 * <p>规则（与组长裁定一致）：
 * <ul>
 *   <li>{@code groupCount} = 截断前真实分组数，含「未知用户」行（若存在）；</li>
 *   <li>{@code truncated} = {@code groupCount > limit}（200 恰好不截断）；</li>
 *   <li>真实用户/知识库按花费降序、key 升序；「未知用户」不参与排序，固定末位；</li>
 *   <li>「其他」行 = 剩余真实分组的精确求和，N = groupCount - 已显示的非 other 行数；</li>
 *   <li>可见行 = 已显示非 other 行 + （truncated ? 1 : 0）；合计 = 可见行之和。</li>
 * </ul>
 */
public final class UsageGroupTruncator {

    public static final int DEFAULT_LIMIT = 200;
    public static final String UNKNOWN_KEY = "unknown";
    public static final String OTHER_KEY = "__other__";
    public static final String UNKNOWN_LABEL = "未知用户（无归属）";

    private UsageGroupTruncator() {
    }

    /** 聚合行（Service 从 SQL Map 转换；纯函数只认识这个形态）。 */
    public record Group(String key, String label, String kbId, String userId,
                        int questionCount, double promptTokens, double completionTokens,
                        double cacheHitTokens, BigDecimal costUsd, long latencyMsSum,
                        int interruptedCount) {

        public double avgLatencyMs() {
            return questionCount == 0 ? 0.0 : latencyMsSum / (double) questionCount;
        }
    }

    public record Truncation(List<Group> rows, boolean truncated, int groupCount) {
    }

    /**
     * @param groups     全部分组（可含 {@code key="unknown"}，不得含 {@code __other__}）
     * @param hasUnknown 是否存在 user_id 为 NULL 的分组
     * @param limit      可见非 other 行上限（默认 200）
     */
    public static Truncation truncate(List<Group> groups, boolean hasUnknown, int limit) {
        if (groups == null) {
            throw new IllegalArgumentException("groups 不能为 null");
        }
        if (limit < 1) {
            throw new IllegalArgumentException("limit 必须 >= 1");
        }
        List<Group> real = new ArrayList<>(groups.size());
        Group unknown = null;
        for (Group group : groups) {
            if (UNKNOWN_KEY.equals(group.key())) {
                if (unknown != null) {
                    throw new IllegalArgumentException("未知用户分组重复");
                }
                unknown = group;
            } else if (OTHER_KEY.equals(group.key())) {
                throw new IllegalArgumentException("输入不得包含 " + OTHER_KEY);
            } else {
                real.add(group);
            }
        }
        if (hasUnknown && unknown == null) {
            throw new IllegalArgumentException("hasUnknown=true 但缺少 key=unknown 分组");
        }
        if (!hasUnknown && unknown != null) {
            throw new IllegalArgumentException("存在 key=unknown 分组但 hasUnknown=false");
        }
        real.sort(Comparator.comparing(Group::costUsd).reversed().thenComparing(Group::key));

        int groupCount = real.size() + (hasUnknown ? 1 : 0);
        boolean truncated = groupCount > limit;
        int shownReal = truncated
                ? Math.max(0, limit - (hasUnknown ? 1 : 0))
                : real.size();

        List<Group> rows = new ArrayList<>(shownReal + (hasUnknown ? 1 : 0) + (truncated ? 1 : 0));
        rows.addAll(real.subList(0, shownReal));
        if (hasUnknown) {
            rows.add(unknown);
        }
        if (truncated) {
            rows.add(sumRest(real.subList(shownReal, real.size())));
        }
        return new Truncation(List.copyOf(rows), truncated, groupCount);
    }

    private static Group sumRest(List<Group> rest) {
        int questionCount = 0;
        int interruptedCount = 0;
        double prompt = 0.0;
        double completion = 0.0;
        double cache = 0.0;
        long latency = 0L;
        BigDecimal cost = BigDecimal.ZERO;
        for (Group group : rest) {
            questionCount = Math.addExact(questionCount, group.questionCount());
            interruptedCount = Math.addExact(interruptedCount, group.interruptedCount());
            prompt += group.promptTokens();
            completion += group.completionTokens();
            cache += group.cacheHitTokens();
            latency = Math.addExact(latency, group.latencyMsSum());
            cost = cost.add(group.costUsd());
        }
        return new Group(OTHER_KEY, "其他（" + rest.size() + " 个分组）", null, null,
                questionCount, prompt, completion, cache, cost, latency, interruptedCount);
    }
}