package com.example.ragagent.manage.admin.table;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.example.ragagent.manage.admin.table.TableCardRepository.StoredColumn;
import com.example.ragagent.manage.admin.table.TableCardRepository.StoredTable;

/** A6 卡片文本：PII（列名进、值不进）、caption 保留年级班级、评审列标注、长度/列边界。 */
class TableCardTextBuilderTest {

    private final TableCardsProperties props = new TableCardsProperties();
    private final TableCardTextBuilder builder = new TableCardTextBuilder(props);

    private static StoredTable table(String caption) {
        return new StoredTable(11L, 1L, 2L, caption, "sheet:花名册", "花名册", 1, 6,
                "PARTIAL", 1);
    }

    private static StoredColumn column(int index, String header, String type, String group,
                                       boolean needsReview) {
        return new StoredColumn(index, header, header, type, group, needsReview);
    }

    @Test
    void keepsClassNameButDropsNameAndStudentIdSamples() {
        List<StoredColumn> columns = List.of(
                column(0, "班级", "TEXT", "DIM", false),
                column(1, "姓名", "TEXT", "DIM", false),
                column(2, "学号", "TEXT", "ID", false),
                column(3, "金额", "MONEY", "MEASURE", false));
        Map<Integer, List<String>> samples = new LinkedHashMap<>();
        samples.put(0, List.of("一年级三班"));
        samples.put(1, List.of("张三"));
        samples.put(2, List.of("20260001"));
        samples.put(3, List.of("1200"));

        TableCardTextBuilder.CardText card = builder.build(
                table("一年级三班花名册"), columns, samples);

        assertThat(card.text()).contains("标题：一年级三班花名册")
                .contains("班级|班级|TEXT|DIM")
                .contains("姓名|姓名|TEXT|DIM")
                .contains("学号|学号|TEXT|ID")
                .contains("示例：班级=一年级三班")
                .doesNotContain("张三")
                .doesNotContain("20260001");
        assertThat(card.usableColumns()).isEqualTo(4);
        assertThat(card.cardVersion()).startsWith("v1:").hasSize(35);
        assertThat(card.text()).hasSizeLessThanOrEqualTo(props.getMaxCardChars());
    }

    @Test
    void masksPersonNameInCaptionAndKeepsClassOrYear() {
        assertThat(builder.build(table("张三的成绩单"), List.of(column(0, "班级", "TEXT", "DIM",
                false)), Map.of(0, List.of("三班"))).text())
                .contains("标题：<masked>的成绩单").doesNotContain("张三");
        assertThat(builder.build(table("2026级成绩单"), List.of(column(0, "班级", "TEXT", "DIM",
                false)), Map.of(0, List.of("三班"))).text())
                .contains("标题：2026级成绩单");
        assertThat(builder.build(table("一年级三班花名册"), List.of(column(0, "班级", "TEXT",
                "DIM", false)), Map.of()).text())
                .contains("标题：一年级三班花名册");
    }

    @Test
    void reviewColumnIsMarkedButHasNoSamples() {
        List<StoredColumn> columns = List.of(column(0, "班级", "TEXT", "DIM", false),
                column(1, "神秘列Z", "TEXT", "TEXT", true));
        Map<Integer, List<String>> samples = new LinkedHashMap<>();
        samples.put(0, List.of("三班"));
        samples.put(1, List.of("说明一"));

        TableCardTextBuilder.CardText card = builder.build(table("花名册"), columns, samples);

        assertThat(card.text()).contains("神秘列Z|神秘列Z|TEXT|TEXT|待确认")
                .doesNotContain("说明一");
        assertThat(card.usableColumns()).isEqualTo(1);
    }

    @Test
    void zeroUsableColumnsProducesNoCard() {
        List<StoredColumn> columns = List.of(column(0, "神秘列Z", "TEXT", "TEXT", true));

        TableCardTextBuilder.CardText card = builder.build(table("花名册"), columns, Map.of());

        assertThat(card.text()).isEmpty();
        assertThat(card.usableColumns()).isZero();
    }

    @Test
    void truncatesAtColumnBoundaryUnderLimit() {
        List<StoredColumn> columns = new java.util.ArrayList<>();
        Map<Integer, List<String>> samples = new LinkedHashMap<>();
        for (int i = 0; i < 60; i++) {
            columns.add(column(i, "类别字段" + i, "TEXT", "DIM", false));
            samples.put(i, List.of("类别" + i));
        }

        TableCardTextBuilder.CardText card = builder.build(table("大表统计"), columns, samples);

        assertThat(card.text()).hasSizeLessThanOrEqualTo(props.getMaxCardChars());
        assertThat(card.text()).contains("表卡片v1").contains("标题：大表统计");
        assertThat(card.text()).doesNotContain("\uD800");
        // P2-3：列数 ≤ max-card-columns；被截断列的样例绝不回填
        assertThat(card.warnings()).contains("COLUMN_TRUNCATED");
        assertThat(card.text()).doesNotContain("类别字段40=类别40");
        assertThat(card.text()).doesNotContain("类别字段59=");
    }

    @Test
    void cardVersionChangesWhenTextChanges() {
        List<StoredColumn> columns = List.of(column(0, "班级", "TEXT", "DIM", false));

        String first = builder.build(table("花名册"), columns, Map.of(0, List.of("一班")))
                .cardVersion();
        String second = builder.build(table("花名册"), columns, Map.of(0, List.of("二班")))
                .cardVersion();

        assertThat(first).isNotEqualTo(second);
    }
}