package com.example.ragagent.manage.admin.table.tool;

import java.util.List;
import java.util.Map;

import com.example.ragagent.manage.admin.table.TableSearchService.TableHit;

/**
 * 意图门判定结果（设计 §5.1/§5.4）：最终 route 只有 RAG/TOOL。
 *
 * <p>{@link #toMeta()} 只输出 route/rule/probeScore/calls/tableIds，不含问题/参数/结果原文。
 * {@code candidates} 仅供工具路由内部复用 probe 命中（一次 discover），不进 meta。</p>
 */
public record GateDecision(Route route, String rule, Double probeScore, int calls,
                           List<Long> tableIds, List<TableHit> candidates) {

    /** 最终路由。 */
    public enum Route {
        RAG, TOOL
    }

    public GateDecision {
        tableIds = tableIds == null ? List.of() : List.copyOf(tableIds);
        candidates = candidates == null ? List.of() : List.copyOf(candidates);
    }

    public static GateDecision rag(String rule, int calls, Double probeScore,
                                   List<Long> tableIds) {
        return rag(rule, calls, probeScore, tableIds, List.of());
    }

    public static GateDecision rag(String rule, int calls, Double probeScore,
                                   List<Long> tableIds, List<TableHit> candidates) {
        return new GateDecision(Route.RAG, rule, probeScore, calls, tableIds, candidates);
    }

    public static GateDecision tool(String rule, int calls, Double probeScore,
                                    List<Long> tableIds) {
        return tool(rule, calls, probeScore, tableIds, List.of());
    }

    public static GateDecision tool(String rule, int calls, Double probeScore,
                                    List<Long> tableIds, List<TableHit> candidates) {
        return new GateDecision(Route.TOOL, rule, probeScore, calls, tableIds, candidates);
    }

    public boolean isTool() {
        return route == Route.TOOL;
    }

    /** SSE meta.toolAgent（additive；无值时省略 probeScore）。 */
    public Map<String, Object> toMeta() {
        Map<String, Object> meta = new java.util.LinkedHashMap<>();
        meta.put("route", route.name().toLowerCase(java.util.Locale.ROOT));
        meta.put("rule", rule);
        if (probeScore != null) {
            meta.put("probeScore", probeScore);
        }
        meta.put("calls", calls);
        meta.put("tableIds", tableIds.stream().map(String::valueOf).toList());
        return meta;
    }

    /** 候选表（内部传递，不进 meta）。 */
    public record Probe(double score, List<TableHit> hits, boolean confirmed) {
    }
}