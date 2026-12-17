package com.example.ragagent.manage.admin.eval;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 评测指标计算（G4）——**必须与 tools/eval/run_baseline.py 完全一致**：
 *
 * <ul>
 *   <li>命中判定：expected span 出现在 top-5 任一分段 content 中；match_mode=all 时要求全部
 *       span 命中，默认 any；no_answer 题不产生 span，正确拒答 = 返回 0 命中。</li>
 *   <li>Recall@5 / MRR@5 / nDCG@5 只统计 <b>非 no_answer</b> 题（no_answer 不计入分母）。</li>
 *   <li>nDCG（P1.1-S17 修正口径）：<b>同一 span 只在它首次出现的 rank 计一次分</b>——
 *       DCG = Σ_rank (该 rank 首次命中的 span 个数) / log2(rank+1)；
 *       IDCG = 理想命中数（all=|spans|，否则 1，上限 5）前 k 位 1/log2(rank+1) 之和；
 *       nDCG = min(DCG/IDCG, 1.0)。<b>单题 nDCG 必 ≤ 1。</b>
 *       旧口径「每个含 span 的 rank 都加分」在切分重叠（同一 span 出现在 top5 多条 chunk）
 *       时会重复计分：实测 MKB-01 5 条同 span 旧值 2.9485，修正后 1.0；单 span 只命中一次
 *       时新旧完全等价（保证与历史基线可比）。</li>
 *   <li>p50/p95 使用线性插值（与脚本 percentile 同算法）。</li>
 * </ul>
 */
public final class EvalMetrics {

    private EvalMetrics() {
    }

    /** 单题评分结果。 */
    public record CaseScore(boolean passed, int firstHitRank, double ndcg5,
                            List<String> expectedSpans, List<String> hitSpans) {
    }

    /** 一条命中（仅需 content 用于 span 匹配）。 */
    public record ScoredHit(String content) {
    }

    /** 单题评分：expectedSpans 为空（no_answer）时 passed=false，由拒答率单独统计。 */
    public static CaseScore scoreCase(List<String> expectedSpans, String matchMode,
                                      List<ScoredHit> topHits) {
        // 防御：空/空白 span 一律丢弃——否则 contains("") 恒真会把未命中误判为命中
        List<String> spans = expectedSpans == null ? List.of()
                : expectedSpans.stream().filter(s -> s != null && !s.isBlank()).toList();
        List<ScoredHit> top5 = topHits == null ? List.of()
                : topHits.subList(0, Math.min(5, topHits.size()));
        if (spans.isEmpty()) {
            return new CaseScore(false, 0, 0.0, List.of(), List.of());
        }
        boolean all = "all".equalsIgnoreCase(matchMode);
        int firstRank = 0;
        // 首次命中集合：同一 span 在后续 rank 重复出现不再计分（S17 口径修正）
        java.util.LinkedHashSet<String> hitSpans = new java.util.LinkedHashSet<>();
        double dcg = 0.0;
        for (int i = 0; i < top5.size(); i++) {
            String content = top5.get(i).content() == null ? "" : top5.get(i).content();
            int firstHits = 0;
            for (String span : spans) {
                if (!hitSpans.contains(span) && content.contains(span)) {
                    hitSpans.add(span);
                    firstHits++;
                }
            }
            if (firstRank == 0 && firstHits > 0) {
                firstRank = i + 1;
            }
            // 该 rank 只按「首次命中的 span 个数」计分，重复出现记 0
            dcg += firstHits / log2(i + 2);
        }
        boolean passed = all ? hitSpans.size() == new java.util.HashSet<>(spans).size()
                : !hitSpans.isEmpty();
        int idealCount = all ? new java.util.HashSet<>(spans).size() : 1;
        int idealHits = Math.min(idealCount, 5);
        double idcg = 0.0;
        for (int rank = 1; rank <= idealHits; rank++) {
            idcg += 1.0 / log2(rank + 1);
        }
        double ndcg = idcg == 0 ? 0.0 : Math.min(dcg / idcg, 1.0);
        return new CaseScore(passed, firstRank, ndcg, spans, new ArrayList<>(hitSpans));
    }

    private static double log2(double v) {
        return Math.log(v) / Math.log(2);
    }

    /** 汇总（与脚本 summary 字段同构；数值用 double/int）。 */
    public static Map<String, Object> summarize(List<Row> rows) {
        List<Row> answers = rows.stream().filter(r -> !"no_answer".equals(r.difficulty())).toList();
        List<Row> noAnswers = rows.stream().filter(r -> "no_answer".equals(r.difficulty())).toList();
        int answerCount = answers.size();
        int noAnswerCount = noAnswers.size();

        double recall = answerCount == 0 ? 0.0
                : (double) answers.stream().filter(Row::passed).count() / answerCount;
        double mrr = answerCount == 0 ? 0.0
                : answers.stream().filter(r -> r.firstHitRank() > 0)
                        .mapToDouble(r -> 1.0 / r.firstHitRank()).sum() / answerCount;
        double ndcg = answerCount == 0 ? 0.0
                : answers.stream().mapToDouble(Row::ndcg5).sum() / answerCount;
        double refusal = noAnswerCount == 0 ? 0.0
                : (double) noAnswers.stream().filter(Row::refused).count() / noAnswerCount;

        Map<String, Object> byDifficulty = new TreeMap<>();
        for (String difficulty : rows.stream().map(Row::difficulty).distinct().sorted().toList()) {
            List<Row> group = rows.stream().filter(r -> r.difficulty().equals(difficulty)).toList();
            if ("no_answer".equals(difficulty)) {
                byDifficulty.put(difficulty, Map.of(
                        "count", group.size(),
                        "correct_refusal_rate", group.isEmpty() ? 0.0
                                : (double) group.stream().filter(Row::refused).count() / group.size()));
            } else {
                byDifficulty.put(difficulty, Map.of(
                        "count", group.size(),
                        "recall_at_5", group.isEmpty() ? 0.0
                                : (double) group.stream().filter(Row::passed).count() / group.size(),
                        "mrr_at_5", group.isEmpty() ? 0.0
                                : group.stream().filter(r -> r.firstHitRank() > 0)
                                        .mapToDouble(r -> 1.0 / r.firstHitRank()).sum() / group.size(),
                        "ndcg_at_5", group.isEmpty() ? 0.0
                                : group.stream().mapToDouble(Row::ndcg5).sum() / group.size()));
            }
        }
        double p50 = percentile(rows.stream().mapToDouble(Row::latencyMs).boxed().toList(), 50);
        double p95 = percentile(rows.stream().mapToDouble(Row::latencyMs).boxed().toList(), 95);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("question_count", rows.size());
        out.put("answer_question_count", answerCount);
        out.put("no_answer_question_count", noAnswerCount);
        out.put("recall_at_5", recall);
        out.put("mrr_at_5", mrr);
        out.put("ndcg_at_5", ndcg);
        out.put("correct_refusal_rate", refusal);
        out.put("p50_ms", p50);
        out.put("p95_ms", p95);
        out.put("by_difficulty", byDifficulty);
        return out;
    }

    /** 一行逐题结果（runner 与指标计算的中间形态）。 */
    public record Row(String difficulty, boolean passed, boolean refused,
                      int firstHitRank, double ndcg5, int latencyMs) {
    }

    /** 线性插值百分位（与脚本 percentile 一致）。 */
    public static double percentile(List<Double> values, double p) {
        if (values.isEmpty()) {
            return 0.0;
        }
        List<Double> ordered = new ArrayList<>(values);
        ordered.sort(Double::compareTo);
        double rank = (ordered.size() - 1) * p / 100.0;
        int low = (int) Math.floor(rank);
        int high = (int) Math.ceil(rank);
        if (low == high) {
            return ordered.get(low);
        }
        return ordered.get(low) + (ordered.get(high) - ordered.get(low)) * (rank - low);
    }
}