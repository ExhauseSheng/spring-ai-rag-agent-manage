package com.example.ragagent.manage.admin.table.tool;

import java.util.List;
import java.util.Map;

import com.example.ragagent.manage.admin.table.TableSearchService.TableHit;

/**
 * 意图门判定结果（设计 §5.1/§5.4）：最终 route 只有 RAG/TOOL。
 *
 * <p>{@link #toMeta()} 只输出 route/rule/probeScore/calls/tableIds，不含问题/参数/结果原文。</p>
 */
public record GateDecision(Route route, String rule, Double probeScore, int calls,
                           List<Long> tableIds) {

    /** 最终路由。 */
    public enum Route {
        RAG, TOOL
    }

    public static GateDecision rag(String rule, int calls, Double probeScore,
                                   List<Long> tableIds) {
        return new GateDecision(Route.RAG, rule, probeScore, calls,
                tableIds == null ? List.of() : List.copyOf(tableIds));
    }

    public static GateDecision tool(String rule, int calls, Double probeScore,
                                    List<Long> tableIds) {
        return new GateDecision(Route.TOOL, rule, probeScore, calls,
                tableIds == null ? List.of() : List.copyOf(tableIds));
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