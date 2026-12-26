package com.example.ragagent.manage.admin.recall;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import com.example.ragagent.manage.admin.retrieval.RetrievalProperties;

/**
 * B1-B ±3 上下文：own 必留、距离顺序、seq 升序输出、per-hit 预算、截断 flag。
 */
class AdjacentContextAssemblerTest {

    private JdbcTemplate jdbc;
    private RetrievalProperties props;
    private AdjacentContextAssembler assembler;

    @BeforeEach
    void setUp() {
        jdbc = mock(JdbcTemplate.class);
        props = new RetrievalProperties();
        props.getContext().setEnabled(true);
        props.getContext().setRadius(3);
        props.getContext().setMaxTotalChars(12_000);
        props.getContext().setMaxPerHitChars(2_400);
        assembler = new AdjacentContextAssembler(jdbc, props);
    }

    /** 造 seq → content 的行（半径内；单测只用一个文档，直接整表返回）。 */
    private void stubRows(long docId, Map<Integer, String> rows) {
        List<Map<String, Object>> out = new java.util.ArrayList<>();
        for (Map.Entry<Integer, String> entry : rows.entrySet()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("seq", entry.getKey());
            row.put("content", entry.getValue());
            out.add(row);
        }
        when(jdbc.queryForList(anyString(), any(Object[].class))).thenReturn(out);
    }

    @Test
    void ownChunkAlwaysIncludedAndNeighboursInSeqOrder() {
        Map<Integer, String> rows = new LinkedHashMap<>();
        rows.put(2, "B2");
        rows.put(3, "OWN3");
        rows.put(4, "B4");
        rows.put(1, "B1");
        stubRows(7L, rows);

        AdjacentContextAssembler.HitContext ctx = assembler.assemble(7L, 3, "OWN3", "第3页", 2400);

        assertThat(ctx.text()).contains("OWN3").contains("B1").contains("B2").contains("B4");
        // 输出按 seq 升序：B1 在 OWN3 前
        assertThat(ctx.text().indexOf("B1")).isLessThan(ctx.text().indexOf("OWN3"));
        assertThat(ctx.seqFrom()).isEqualTo(1);
        assertThat(ctx.seqTo()).isEqualTo(4);
        assertThat(ctx.truncated()).isFalse();
        assertThat(ctx.sourceRef()).isEqualTo("第3页");
    }

    @Test
    void perHitBudgetSkipsWholeNeighbourAndMarksTruncated() {
        props.getContext().setMaxPerHitChars(10);
        Map<Integer, String> rows = new LinkedHashMap<>();
        rows.put(3, "OWN3");
        rows.put(4, "NEIGHBOUR-TOO-LONG-FOR-BUDGET");
        stubRows(7L, rows);

        AdjacentContextAssembler.HitContext ctx = assembler.assemble(7L, 3, "OWN3", null, 10);

        assertThat(ctx.chars()).isLessThanOrEqualTo(10);
        assertThat(ctx.text()).isEqualTo("OWN3");
        assertThat(ctx.truncated()).isTrue();
    }

    @Test
    void ownChunkIsTruncatedOnlyWhenAloneExceedsBudget() {
        props.getContext().setMaxPerHitChars(10);
        stubRows(7L, Map.of(3, "OWN-CONTENT-LONGER-THAN-BUDGET"));

        AdjacentContextAssembler.HitContext ctx = assembler.assemble(7L, 3, "OWN-CONTENT-LONGER-THAN-BUDGET",
                null, 10);

        assertThat(ctx.chars()).isEqualTo(10);
        assertThat(ctx.text()).isEqualTo("OWN-CONTEN");
        assertThat(ctx.truncated()).isTrue();
    }

    @Test
    void radiusZeroKeepsOwnOnly() {
        props.getContext().setRadius(0);
        stubRows(7L, Map.of(2, "B2", 3, "OWN3", 4, "B4"));

        AdjacentContextAssembler.HitContext ctx = assembler.assemble(7L, 3, "OWN3", null, 2400);

        assertThat(ctx.text()).isEqualTo("OWN3");
        assertThat(ctx.truncated()).isFalse();
    }

    @Test
    void perHitCapShrinksWithMoreHits() {
        assertThat(assembler.perHitCap(5)).isEqualTo(2400);
        assertThat(assembler.perHitCap(8)).isEqualTo(1500);
    }
}