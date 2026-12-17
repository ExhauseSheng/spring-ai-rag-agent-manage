package com.example.ragagent.manage.admin.eval;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

/**
 * G4 指标口径单测：与 tools/eval/run_baseline.py 同算法，用手算值锁定。
 *
 * <p>5 题固定集：3 道答案题（1 道 all 模式双 span）+ 1 道答案题未命中 + 1 道 no_answer。</p>
 */
class EvalMetricsTest {

    private static EvalMetrics.ScoredHit h(String content) {
        return new EvalMetrics.ScoredHit(content);
    }

    @Test
    void recallMrrNdcgAndRefusalMatchHandCalculation() {
        // 题1：span 在 rank1 → passed，firstHit=1，ndcg=1
        EvalMetrics.CaseScore c1 = EvalMetrics.scoreCase(List.of("alpha"), "any",
                List.of(h("alpha text"), h("x"), h("y"), h("z"), h("w")));
        // 题2：span 在 rank3 → passed，firstHit=3，ndcg = (1/log2(4)) / 1 = 0.5
        EvalMetrics.CaseScore c2 = EvalMetrics.scoreCase(List.of("beta"), "any",
                List.of(h("x"), h("y"), h("beta here"), h("z"), h("w")));
        // 题3：all 模式，两 span 分别在 rank1/rank2 → passed，ndcg = (1 + 1/log2(3)) / (1 + 1/log2(3)) = 1
        EvalMetrics.CaseScore c3 = EvalMetrics.scoreCase(List.of("g1", "g2"), "all",
                List.of(h("g1 a"), h("g2 b"), h("x"), h("y"), h("z")));
        // 题4：span 不在 top5 → 未命中，firstHit=0，ndcg=0
        EvalMetrics.CaseScore c4 = EvalMetrics.scoreCase(List.of("delta"), "any",
                List.of(h("x"), h("y"), h("z"), h("u"), h("v")));
        // 题5：no_answer（span 空）→ 不算 passed，拒答由 hits 空单独判定
        EvalMetrics.CaseScore c5 = EvalMetrics.scoreCase(List.of(), "any", List.of());

        assertThat(c1.passed()).isTrue();
        assertThat(c1.firstHitRank()).isEqualTo(1);
        assertThat(c1.ndcg5()).isEqualTo(1.0);
        assertThat(c2.passed()).isTrue();
        assertThat(c2.firstHitRank()).isEqualTo(3);
        assertThat(c2.ndcg5()).isCloseTo(0.5, org.assertj.core.data.Offset.offset(1e-9));
        assertThat(c3.passed()).isTrue();
        assertThat(c3.ndcg5()).isCloseTo(1.0, org.assertj.core.data.Offset.offset(1e-9));
        assertThat(c4.passed()).isFalse();
        assertThat(c4.firstHitRank()).isZero();
        assertThat(c5.passed()).isFalse();

        List<EvalMetrics.Row> rows = List.of(
                new EvalMetrics.Row("direct", c1.passed(), false, c1.firstHitRank(), c1.ndcg5(), 10),
                new EvalMetrics.Row("paraphrase", c2.passed(), false, c2.firstHitRank(), c2.ndcg5(), 20),
                new EvalMetrics.Row("table", c3.passed(), false, c3.firstHitRank(), c3.ndcg5(), 30),
                new EvalMetrics.Row("multi_doc", c4.passed(), false, c4.firstHitRank(), c4.ndcg5(), 40),
                new EvalMetrics.Row("no_answer", false, true, 0, 0.0, 50));
        Map<String, Object> summary = EvalMetrics.summarize(rows);

        // 答案题 4 道，通过 3 道 → Recall 0.75
        assertThat(summary.get("recall_at_5")).isEqualTo(0.75);
        // MRR = (1/1 + 1/3 + 1/1 + 0)/4 = 0.5833…
        assertThat((Double) summary.get("mrr_at_5")).isCloseTo(0.5833333,
                org.assertj.core.data.Offset.offset(1e-6));
        // nDCG = (1 + 0.5 + 1 + 0)/4 = 0.625
        assertThat((Double) summary.get("ndcg_at_5")).isCloseTo(0.625,
                org.assertj.core.data.Offset.offset(1e-9));
        // no_answer 1 道且零命中 → 拒答率 1.0
        assertThat(summary.get("correct_refusal_rate")).isEqualTo(1.0);
        assertThat(summary.get("answer_question_count")).isEqualTo(4);
        assertThat(summary.get("no_answer_question_count")).isEqualTo(1);
    }

    @Test
    void noAnswerQuestionsExcludedFromRecallDenominator() {
        List<EvalMetrics.Row> rows = List.of(
                new EvalMetrics.Row("direct", true, false, 1, 1.0, 5),
                new EvalMetrics.Row("no_answer", false, false, 0, 0.0, 5));
        Map<String, Object> summary = EvalMetrics.summarize(rows);
        // 分母只算 1 道答案题 → Recall 1.0（不是 0.5）
        assertThat(summary.get("recall_at_5")).isEqualTo(1.0);
        // 拒答失败（有命中）→ 0.0
        assertThat(summary.get("correct_refusal_rate")).isEqualTo(0.0);
    }

    @Test
    void percentileUsesLinearInterpolation() {
        List<Double> values = List.of(10.0, 20.0, 30.0, 40.0, 50.0);
        assertThat(EvalMetrics.percentile(values, 50)).isEqualTo(30.0);
        // p95: rank=(5-1)*0.95=3.8 → 40 + (50-40)*0.8 = 48
        assertThat(EvalMetrics.percentile(values, 95)).isCloseTo(48.0,
                org.assertj.core.data.Offset.offset(1e-9));
        assertThat(EvalMetrics.percentile(List.of(), 95)).isZero();
    }

    @Test
    void blankSpanNeverMatches() {
        // 空串 span 会让 contains("") 恒真——必须视为无 span（no_answer 题的 answer_span=""）
        EvalMetrics.CaseScore score = EvalMetrics.scoreCase(List.of(), "any",
                List.of(h("anything"), h("x"), h("y"), h("z"), h("w")));
        assertThat(score.passed()).isFalse();
        assertThat(score.firstHitRank()).isZero();
    }

    @Test
    void repeatedSpanCountsOnlyAtFirstRankAndNdcgNeverExceedsOne() {
        // S17 回归：MKB-01 场景——top5 五条 chunk 都含同一 span（切分重叠）。
        // 旧口径：每个 rank 都加分 → DCG=1+1/log2(3)+…≈2.9485（>1）；新口径只在 rank1 计一次 → 1.0。
        EvalMetrics.CaseScore repeated = EvalMetrics.scoreCase(List.of("same-span"), "any",
                List.of(h("same-span 1"), h("same-span 2"), h("same-span 3"),
                        h("same-span 4"), h("same-span 5")));
        assertThat(repeated.passed()).isTrue();
        assertThat(repeated.firstHitRank()).isEqualTo(1);
        assertThat(repeated.ndcg5()).isEqualTo(1.0);

        // 单 span 只命中一次：rank1 → 1.0；rank3 → 1/log2(4)=0.5（与旧口径一致，防回归）
        assertThat(EvalMetrics.scoreCase(List.of("alpha"), "any",
                List.of(h("alpha"), h("x"), h("y"), h("z"), h("w"))).ndcg5()).isEqualTo(1.0);
        assertThat(EvalMetrics.scoreCase(List.of("beta"), "any",
                List.of(h("x"), h("y"), h("beta"), h("z"), h("w"))).ndcg5())
                .isCloseTo(0.5, org.assertj.core.data.Offset.offset(1e-9));

        // mode=all：两个 span 分别落在 rank1/rank2 → 1.0
        EvalMetrics.CaseScore all = EvalMetrics.scoreCase(List.of("g1", "g2"), "all",
                List.of(h("g1"), h("g2"), h("x"), h("y"), h("z")));
        assertThat(all.ndcg5()).isCloseTo(1.0, org.assertj.core.data.Offset.offset(1e-9));

        // 全域不变量：0 <= nDCG <= 1
        for (EvalMetrics.CaseScore score : List.of(repeated, all,
                EvalMetrics.scoreCase(List.of("delta"), "any",
                        List.of(h("x"), h("y"), h("z"), h("u"), h("v"))))) {
            assertThat(score.ndcg5()).isBetween(0.0, 1.0);
        }
    }

    @Test
    void allModeRequiresEverySpan() {
        // all 模式只命中一个 span → 不通过
        EvalMetrics.CaseScore score = EvalMetrics.scoreCase(List.of("g1", "g2"), "all",
                List.of(h("g1 a"), h("x"), h("y"), h("z"), h("w")));
        assertThat(score.passed()).isFalse();
        // any 模式下同样输入 → 通过
        assertThat(EvalMetrics.scoreCase(List.of("g1", "g2"), "any",
                List.of(h("g1 a"), h("x"), h("y"), h("z"), h("w"))).passed()).isTrue();
    }
}