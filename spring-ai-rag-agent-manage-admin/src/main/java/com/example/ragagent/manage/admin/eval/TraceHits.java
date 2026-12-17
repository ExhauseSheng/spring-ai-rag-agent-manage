package com.example.ragagent.manage.admin.eval;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.example.ragagent.manage.admin.recall.dto.RecallResult;

/**
 * trace / 评测落库用的命中快照（字段名与离线脚本 {@code compact_hits} 对齐）。
 *
 * <p>P1.1-S15 F6：{@code hits_json} 从 TEXT 升 MEDIUMTEXT（V9）之外，还要在落库前把
 * 每段 {@code content} 截断（trace 用 500 字，与 {@code EvalService.compactHits} 同口径）——
 * 20 段×2000 字的长文会让单行接近 100KB，截断后单行稳定在 ~10KB 级。
 * <b>只影响落库快照，不影响接口返回给前端的 hits。</b></p>
 */
public final class TraceHits {

    /** trace 落库的单段 content 上限（字符）。 */
    public static final int TRACE_CONTENT_MAX_CHARS = 500;

    private TraceHits() {
    }

    /** 组装 compact 命中列表；{@code maxContentChars <= 0} 表示不截断（评测详情沿用全量）。 */
    public static List<Map<String, Object>> compact(List<RecallResult.Hit> hits, int maxContentChars) {
        if (hits == null || hits.isEmpty()) {
            return List.of();
        }
        List<Map<String, Object>> out = new ArrayList<>(hits.size());
        for (RecallResult.Hit h : hits) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("rank", h.rank());
            m.put("score", h.score());
            m.put("docId", h.docId() == null ? null : String.valueOf(h.docId()));
            m.put("chunkId", h.chunkId() == null ? null : String.valueOf(h.chunkId()));
            m.put("chunkSeq", h.chunkSeq());
            m.put("filename", h.filename());
            m.put("source", h.source());
            m.put("fusionScore", h.fusionScore());
            m.put("rerankScore", h.rerankScore());
            m.put("content", truncate(h.content(), maxContentChars));
            out.add(m);
        }
        return out;
    }

    private static String truncate(String value, int max) {
        if (value == null || max <= 0 || value.length() <= max) {
            return value;
        }
        return value.substring(0, max);
    }
}