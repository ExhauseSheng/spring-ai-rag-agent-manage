package com.example.ragagent.manage.admin.table;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import org.junit.jupiter.api.Test;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** A5 种子字典：解析/归一/精确与包含匹配，以及「不得含题库期望 span」的仓库内检查。 */
class ColumnDictionaryTest {

    @Test
    void parsesSeedRowsAndConflictsByPriority() {
        String tsv = """
                # canonical\tsynonyms\ttype\tgroup\tpriority
                日期\t日期|时间\tDATE\tTIME\t100
                金额\t金额|总额\tMONEY\tMEASURE\t100
                旧日期\t日期\tDATE\tTIME\t10
                坏行\t只有两列
                """;
        ColumnDictionary dictionary = new ColumnDictionary(new StringReader(tsv));

        assertThat(dictionary.matchExact("日期").canonical()).isEqualTo("日期");
        assertThat(dictionary.matchExact("时间").canonical()).isEqualTo("日期");
        assertThat(dictionary.matchExact("金额").type()).isEqualTo("MONEY");
        assertThat(dictionary.entries()).containsKeys("日期", "时间", "金额", "总额");
    }

    @Test
    void normalizesUnitsBracketsCaseAndSeparators() {
        assertThat(TableDictionaryProperties.normalize(" 客户名称（全称）* "))
                .isEqualTo("客户名称 全称");
        assertThat(TableDictionaryProperties.normalize("Order_Amount (USD)"))
                .isEqualTo("order amount usd");
        assertThat(TableDictionaryProperties.normalize("金额（元）")).isEqualTo("金额");
        assertThat(TableDictionaryProperties.normalize("ＡＢＣ１２３")).isEqualTo("abc123");
        assertThat(TableDictionaryProperties.normalize(null)).isEmpty();
    }

    @Test
    void matchesContainsWithLongestAlias() {
        ColumnDictionary dictionary = new ColumnDictionary(new StringReader(
                "客户\t客户|客户名称\tDIM\tTEXT\t90\n金额\t金额\tMONEY\tMEASURE\t100\n"));

        ColumnDictionary.Match match = dictionary.matchContains("客户名称 全称");
        assertThat(match).isNotNull();
        assertThat(match.canonical()).isEqualTo("客户");
        assertThat(match.contains()).isTrue();
        assertThat(dictionary.matchContains("完全无关")).isNull();
    }

    @Test
    void shippedSeedLoads() {
        ColumnDictionary dictionary = new ColumnDictionary(new TableDictionaryProperties());

        assertThat(dictionary.size()).isGreaterThan(10);
        assertThat(dictionary.matchExact("金额").type()).isEqualTo("MONEY");
        assertThat(dictionary.matchExact("学号").group()).isEqualTo("ID");
    }

    /**
     * 种子词典不得含题库期望 span/答案句（评测污染）：zh 词不出现在任何英文 span 里是自然成立的，
     * 关键是不能把整句答案当列名——因此限制单条长度并逐条比对标准化后的 span。
     */
    @Test
    void seedDoesNotLeakGoldenExpectedSpans() throws Exception {
        Path golden = Path.of("..", "docs", "eval", "golden-set-v2.json");
        assertThat(Files.exists(golden)).as("题库缺失则本检查无法成立").isTrue();
        JsonNode root = new ObjectMapper().readTree(
                Files.readString(golden, StandardCharsets.UTF_8));
        ColumnDictionary dictionary = new ColumnDictionary(new TableDictionaryProperties());
        int checked = 0;
        for (JsonNode question : root.path("questions")) {
            for (JsonNode span : question.path("expected_spans")) {
                String text = span.asString("");
                if (text.isBlank()) {
                    continue;
                }
                checked++;
                for (Map.Entry<String, ColumnDictionary.Match> entry
                        : dictionary.entries().entrySet()) {
                    // 只对中文词条做包含检查：Latin 词条（ID/no）当子串会在英文句子里误命中
                    if (!entry.getKey().matches(".*[\\u4e00-\\u9fff].*")) {
                        assertThat(text).as("latin 词条不得等于整条 span")
                                .isNotEqualToIgnoringCase(entry.getKey());
                        continue;
                    }
                    assertThat(text).as("zh 列名不得出现在期望 span 中：%s", entry.getKey())
                            .doesNotContain(entry.getKey());
                    assertThat(entry.getKey().length()).as("列名词条不得是整句")
                            .isLessThanOrEqualTo(20);
                    assertThat(entry.getValue().canonical().length())
                            .as("canonical 不得是整句").isLessThanOrEqualTo(20);
                }
            }
        }
        assertThat(checked).isGreaterThan(50);
    }
}