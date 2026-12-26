package com.example.ragagent.manage.admin.recall;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import com.example.ragagent.manage.admin.retrieval.RetrievalProperties;

/**
 * B1-B 真实 ±3 邻接上下文（单一来源）：own chunk + 同文档 {@code seq±radius}，
 * 供 ChatService prompt 与 EvalService/gate loose 共用 —— 产品上下文与评测口径从此同一份文本。
 *
 * <p><b>预算与顺序</b>（方案 §3.2，组长 §7.5 通过）：own 必留（只截 own，不截邻居）；
 * 邻居按距离 {@code 1,-1,2,-2,3,-3} 整段加入（不做半段截断）；超出 per-hit 预算即跳过并置
 * {@code truncated=true}；输出按 {@code seq} 升序拼接。不跨文档、不把未用预算挪给别 hit。</p>
 */
@Component
public class AdjacentContextAssembler {

    private final JdbcTemplate jdbc;
    private final RetrievalProperties props;

    public AdjacentContextAssembler(JdbcTemplate jdbc, RetrievalProperties props) {
        this.jdbc = jdbc;
        this.props = props;
    }

    public boolean isEnabled() {
        return props != null && props.getContext() != null && props.getContext().isEnabled();
    }

    /** 单个 final hit 的上下文结果。 */
    public record HitContext(String text, int chars, boolean truncated, Integer seqFrom, Integer seqTo,
                             String sourceRef) {
        static HitContext plain(String text, String sourceRef) {
            return new HitContext(text == null ? "" : text, text == null ? 0 : text.length(),
                    false, null, null, sourceRef);
        }
    }

    /** per-hit 预算：{@code min(max-per-hit, max-total / hitCount)}（topN=8 时自动降到 1500）。 */
    int perHitCap(int hitCount) {
        RetrievalProperties.Context cfg = props.getContext();
        int total = Math.max(0, cfg.getMaxTotalChars());
        int perHit = Math.max(0, cfg.getMaxPerHitChars());
        int count = Math.max(1, hitCount);
        int byTotal = total <= 0 ? perHit : total / count;
        if (perHit <= 0) {
            return byTotal <= 0 ? 0 : byTotal;
        }
        return Math.max(1, Math.min(perHit, byTotal <= 0 ? perHit : byTotal));
    }

    /**
     * 组装一条 hit 的上下文。
     *
     * @param docId       文档 id（邻接只在同文档内）
     * @param seq         central chunk 的 seq
     * @param ownContent  central chunk 正文（DB 联查权威值；查不到行时的兜底）
     * @param sourceRef   central chunk 的 source_ref（页码/标题链，可为 null）
     * @param cap         per-hit 预算（字符）
     */
    public HitContext assemble(Long docId, int seq, String ownContent, String sourceRef, int cap) {
        if (docId == null || seq <= 0 || cap <= 0) {
            return HitContext.plain(ownContent, sourceRef);
        }
        int radius = Math.max(0, props.getContext().getRadius());
        Map<Integer, String> rows = new TreeMap<>();
        if (radius > 0) {
            int low = Math.max(1, seq - radius);
            int high = seq + radius;
            for (java.util.Map<String, Object> row : jdbc.queryForList(
                    "SELECT seq, content FROM document_chunk WHERE doc_id = ? AND seq BETWEEN ? AND ? "
                            + "ORDER BY seq", docId, low, high)) {
                Object seqValue = row.get("seq");
                Object contentValue = row.get("content");
                if (seqValue instanceof Number number) {
                    rows.put(number.intValue(), contentValue == null ? "" : contentValue.toString());
                }
            }
        }
        String own = rows.getOrDefault(seq, ownContent);
        if (own == null) {
            own = "";
        }
        List<Integer> order = new ArrayList<>();
        Map<Integer, String> picked = new LinkedHashMap<>();
        int chars = 0;
        boolean truncated = false;
        // own 必留：只有 own 超预算时才截 own
        if (own.length() > cap) {
            picked.put(seq, own.substring(0, cap));
            chars = cap;
            truncated = true;
        } else {
            picked.put(seq, own);
            chars = own.length();
        }
        order.add(seq);
        // 邻居按距离 1,-1,2,-2,… 整段加入
        Set<Integer> tried = new LinkedHashSet<>();
        for (int distance = 1; distance <= radius; distance++) {
            int[] candidates = {seq - distance, seq + distance};
            for (int candidate : candidates) {
                if (candidate <= 0 || !tried.add(candidate)) {
                    continue;
                }
                String content = rows.get(candidate);
                if (content == null || content.isEmpty()) {
                    continue;
                }
                int extra = content.length() + 1; // +1 为拼接换行
                if (chars + extra > cap) {
                    truncated = true;
                    continue;
                }
                picked.put(candidate, content);
                chars += extra;
                order.add(candidate);
            }
        }
        order.sort(Integer::compareTo);
        StringBuilder sb = new StringBuilder(chars);
        for (Integer s : order) {
            String content = picked.get(s);
            if (content == null) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append('\n');
            }
            sb.append(content);
        }
        int from = order.isEmpty() ? seq : order.get(0);
        int to = order.isEmpty() ? seq : order.get(order.size() - 1);
        return new HitContext(sb.toString(), sb.length(), truncated, from, to, sourceRef);
    }
}