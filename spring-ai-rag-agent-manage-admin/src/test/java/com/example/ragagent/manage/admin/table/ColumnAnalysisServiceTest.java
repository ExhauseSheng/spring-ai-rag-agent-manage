package com.example.ragagent.manage.admin.table;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import com.example.ragagent.manage.admin.table.ColumnAnalysisService.TableAnalysis;

/** A5 列分析：归一/匹配/类型阈值/分组/置信度/review + KB 覆盖 + LLM 兜底（默认关）。 */
class ColumnAnalysisServiceTest {

    private static TableCell cell(int row, int col, Object value) {
        if (value instanceof Number number) {
            return new TableCell(row, col, null, null, String.valueOf(number), null,
                    TableCell.CellType.NUMBER, BigDecimal.valueOf(number.doubleValue()),
                    null, null, false, -1, -1, 1, 1, 0.5, List.of());
        }
        return TableCell.text(row, col, String.valueOf(value), null, null);
    }

    private static TableBlock block(String[] headers, List<List<Object>> data) {
        List<TableColumn> columns = new ArrayList<>();
        for (int c = 0; c < headers.length; c++) {
            columns.add(new TableColumn(c, headers[c], headers[c], null));
        }
        List<TableRow> rows = new ArrayList<>();
        List<TableCell> headerCells = new ArrayList<>();
        for (int c = 0; c < headers.length; c++) {
            headerCells.add(TableCell.text(0, c, headers[c], null, null));
        }
        rows.add(new TableRow(0, 1, TableRow.RowType.HEADER, headerCells, headers.length, 0.5,
                List.of()));
        for (int r = 0; r < data.size(); r++) {
            List<TableCell> cells = new ArrayList<>();
            int nonEmpty = 0;
            for (int c = 0; c < headers.length; c++) {
                Object value = c < data.get(r).size() ? data.get(r).get(c) : null;
                TableCell built = value == null ? TableCell.empty(r + 1, c)
                        : cell(r + 1, c, value);
                cells.add(built);
                if (built.valueType() != TableCell.CellType.EMPTY) {
                    nonEmpty++;
                }
            }
            rows.add(new TableRow(r + 1, r + 2, TableRow.RowType.DATA, cells, nonEmpty, 0.5,
                    List.of()));
        }
        return new TableBlock(0, "表", TableBlock.SourceType.DOCX, null, null, null, 1,
                columns, rows, 0.5, List.of(), "test");
    }

    private static ColumnAnalysisService service(JdbcTemplate jdbc,
                                                 List<ColumnDictionaryLlmClient> clients,
                                                 TableDictionaryProperties props) {
        return new ColumnAnalysisService(jdbc, new ColumnDictionary(props), props, clients);
    }

    private static JdbcTemplate jdbc() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForList(anyString(), any(Object[].class))).thenReturn(List.of());
        return jdbc;
    }

    @Test
    void infersNumberAtRatioBoundary() {
        List<List<Object>> data80 = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            data80.add(List.of(i < 8 ? (Object) i : (Object) "文本"));
        }
        TableAnalysis analysis80 = service(jdbc(), List.of(), new TableDictionaryProperties())
                .analyze(1L, block(new String[]{"自定义数值"}, data80));

        List<List<Object>> data79 = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            data79.add(List.of(i < 7 ? (Object) i : (Object) "文本"));
        }
        TableAnalysis analysis79 = service(jdbc(), List.of(), new TableDictionaryProperties())
                .analyze(1L, block(new String[]{"自定义数值"}, data79));

        assertThat(analysis80.columns().get(0).inferredType()).isEqualTo("NUMBER");
        assertThat(analysis79.columns().get(0).inferredType()).isEqualTo("MIXED");
    }

    @Test
    void infersDateBeforeNumberAndBool() {
        List<List<Object>> dates = new ArrayList<>();
        for (int i = 1; i <= 5; i++) {
            dates.add(List.of("2026-01-0" + i));
        }
        TableAnalysis dateAnalysis = service(jdbc(), List.of(), new TableDictionaryProperties())
                .analyze(1L, block(new String[]{"观测值"}, dates));

        List<List<Object>> bools = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            bools.add(List.of(i % 2 == 0 ? "是" : "否"));
        }
        TableAnalysis boolAnalysis = service(jdbc(), List.of(), new TableDictionaryProperties())
                .analyze(1L, block(new String[]{"是否有效"}, bools));

        assertThat(dateAnalysis.columns().get(0).inferredType()).isEqualTo("DATE");
        assertThat(boolAnalysis.columns().get(0).inferredType()).isEqualTo("BOOL");
    }

    @Test
    void seedHintDrivesMoneyTypeAndKeys() {
        List<List<Object>> data = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            data.add(List.of(i * 100));
        }
        TableBlock block = block(new String[]{"客户", "金额", "日期"}, dataEmptyWith(data));

        TableAnalysis analysis = service(jdbc(), List.of(), new TableDictionaryProperties())
                .analyze(1L, block);

        assertThat(analysis.columns().get(1).normalizedName()).isEqualTo("金额");
        assertThat(analysis.columns().get(1).dictionarySource()).isEqualTo("SEED");
        assertThat(analysis.columns().get(1).inferredType()).isEqualTo("MONEY");
        assertThat(analysis.columns().get(0).dictionarySource()).isEqualTo("SEED");
    }

    /** 三列表格只给第一列数据，其余补空（便于单独断言）。 */
    private static List<List<Object>> dataEmptyWith(List<List<Object>> firstCol) {
        List<List<Object>> rows = new ArrayList<>();
        for (List<Object> row : firstCol) {
            rows.add(java.util.Arrays.asList(row.get(0), null, null));
        }
        return rows;
    }

    @Test
    void kbOverrideBeatsSeedAndCarriesTypeGroup() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        Map<String, Object> override = new LinkedHashMap<>();
        override.put("synonym_norm", "金额");
        override.put("canonical_name", "应收金额");
        override.put("target_type", "TEXT");
        override.put("target_group", "DIM");
        when(jdbc.queryForList(anyString(), any(Object[].class))).thenReturn(List.of(override));
        List<List<Object>> data = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            data.add(List.of("文本" + i));
        }

        TableAnalysis analysis = service(jdbc, List.of(), new TableDictionaryProperties())
                .analyze(1L, block(new String[]{"金额"}, data));

        ColumnAnalysisService.ColumnAnalysis column = analysis.columns().get(0);
        assertThat(column.dictionarySource()).isEqualTo("KB_OVERRIDE");
        assertThat(column.normalizedName()).isEqualTo("应收金额");
    }

    @Test
    void detectsLowCardinalityGroupAndSkipsMeasureColumns() {
        List<List<Object>> data = new ArrayList<>();
        String[] customers = {"甲公司", "乙公司"};
        for (int i = 0; i < 10; i++) {
            data.add(List.of(customers[i % 2], "产品" + i, i * 100));
        }
        TableAnalysis analysis = service(jdbc(), List.of(), new TableDictionaryProperties())
                .analyze(1L, block(new String[]{"客户", "产品", "金额"}, data));

        assertThat(analysis.columns().get(0).semanticGroup()).isEqualTo("DIM");
        assertThat(analysis.columns().get(0).groupConfidence().doubleValue()).isPositive();
        assertThat(analysis.columns().get(2).semanticGroup()).as("measure 列不当分组")
                .isIn("MEASURE");
    }

    @Test
    void conflictingHintWithTextSamplesMarksReview() {
        List<List<Object>> data = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            data.add(List.of("说明" + i));
        }
        TableAnalysis analysis = service(jdbc(), List.of(), new TableDictionaryProperties())
                .analyze(1L, block(new String[]{"金额"}, data));

        ColumnAnalysisService.ColumnAnalysis column = analysis.columns().get(0);
        assertThat(column.inferredType()).isEqualTo("MIXED");
        assertThat(column.needsReview()).isTrue();
        assertThat(analysis.needsReview()).isTrue();
    }

    @Test
    void llmDisabledNeverCallsClient() {
        ColumnDictionaryLlmClient client = mock(ColumnDictionaryLlmClient.class);
        when(client.provider()).thenReturn("deepseek");
        List<List<Object>> data = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            data.add(List.of("神秘" + i));
        }

        service(jdbc(), List.of(client), new TableDictionaryProperties())
                .analyze(1L, block(new String[]{"神秘列"}, data));

        verifyNoInteractions(client);
    }

    @Test
    void llmOnlyForReviewColumnsWithMaskedSamplesAndCache() throws Exception {
        TableDictionaryProperties props = new TableDictionaryProperties();
        props.getLlm().setEnabled(true);
        ColumnDictionaryLlmClient client = mock(ColumnDictionaryLlmClient.class);
        when(client.provider()).thenReturn("deepseek");
        when(client.suggest(anyString(), anyList())).thenReturn(
                new ColumnDictionaryLlmClient.Suggestion("神秘", "TEXT", "TEXT", 0.9));
        List<List<Object>> data = new ArrayList<>();
        data.add(List.of("甲"));
        data.add(List.of("乙"));
        data.add(List.of("丙"));
        data.add(List.of("丁"));
        TableBlock block = block(new String[]{"神秘列"}, data);
        ColumnAnalysisService service = service(jdbc(), List.of(client), props);

        TableAnalysis first = service.analyze(1L, block);
        TableAnalysis second = service.analyze(1L, block);

        verify(client, times(1)).suggest(eq("神秘列"), anyList());
        // P2-1：LLM 只是 advisory——不改 canonical/type、不清 review
        assertThat(first.columns().get(0).dictionarySource()).isEqualTo("LLM");
        assertThat(first.columns().get(0).dictionaryReason()).isEqualTo("llm-suggested");
        assertThat(first.columns().get(0).needsReview()).isTrue();
        assertThat(first.columns().get(0).usable()).isFalse();
        assertThat(first.columns().get(0).normalizedName()).isEqualTo("神秘列");
        assertThat(first.columns().get(0).inferredType()).isEqualTo("TEXT");
        assertThat(second.columns().get(0).dictionarySource()).isEqualTo("LLM");
    }

    @Test
    void llmSamplesAreMaskedAndAtMostThree() throws Exception {
        TableDictionaryProperties props = new TableDictionaryProperties();
        props.getLlm().setEnabled(true);
        ColumnDictionaryLlmClient client = mock(ColumnDictionaryLlmClient.class);
        when(client.provider()).thenReturn("deepseek");
        when(client.suggest(anyString(), anyList())).thenReturn(
                new ColumnDictionaryLlmClient.Suggestion("x", "TEXT", "TEXT", 0.5));
        List<List<Object>> data = new ArrayList<>();
        data.add(List.of("user@example.com"));
        data.add(List.of("13800138000"));
        data.add(List.of("甲"));
        data.add(List.of("乙"));
        TableBlock block = block(new String[]{"神秘列"}, data);

        service(jdbc(), List.of(client), props).analyze(1L, block);

        org.mockito.ArgumentCaptor<List<String>> captor =
                org.mockito.ArgumentCaptor.forClass(List.class);
        verify(client).suggest(eq("神秘列"), captor.capture());
        assertThat(captor.getValue()).hasSize(3);
        assertThat(captor.getValue().get(0)).isEqualTo("<masked>");
        assertThat(captor.getValue()).noneMatch(v -> v.contains("@"));
        assertThat(captor.getValue()).noneMatch(v -> v.matches(".*\\d{11}.*"));
    }

    @Test
    void llmFailureKeepsNeedsReview() throws Exception {
        TableDictionaryProperties props = new TableDictionaryProperties();
        props.getLlm().setEnabled(true);
        ColumnDictionaryLlmClient client = mock(ColumnDictionaryLlmClient.class);
        when(client.provider()).thenReturn("deepseek");
        when(client.suggest(anyString(), anyList()))
                .thenThrow(new ColumnLlmException("timeout"));
        List<List<Object>> data = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            data.add(List.of("神秘" + i));
        }

        TableAnalysis analysis = service(jdbc(), List.of(client), props)
                .analyze(1L, block(new String[]{"神秘列"}, data));

        assertThat(analysis.columns().get(0).needsReview()).isTrue();
        assertThat(analysis.columns().get(0).dictionarySource()).isEqualTo("NONE");
        verify(client).suggest(anyString(), anyList());
    }

    @Test
    void emptyColumnIsEmptyType() {
        List<List<Object>> data = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            data.add(java.util.Arrays.asList((Object) null));
        }
        TableAnalysis analysis = service(jdbc(), List.of(), new TableDictionaryProperties())
                .analyze(1L, block(new String[]{"空列"}, data));

        assertThat(analysis.columns().get(0).inferredType()).isEqualTo("EMPTY");
    }

    /** P1-3：KB_OVERRIDE 的 target_type 强制生效（数字样本也不得判 MIXED）。 */
    @Test
    void overrideTypeIsForcedEvenWithNumericSamples() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        Map<String, Object> override = new LinkedHashMap<>();
        override.put("synonym_norm", "学号");
        override.put("canonical_name", "学生学号");
        override.put("target_type", "TEXT");
        override.put("target_group", "ID");
        when(jdbc.queryForList(anyString(), any(Object[].class))).thenReturn(List.of(override));
        List<List<Object>> data = new ArrayList<>();
        for (int i = 1; i <= 5; i++) {
            data.add(List.of("2026000" + i));
        }

        TableAnalysis analysis = service(jdbc, List.of(), new TableDictionaryProperties())
                .analyze(1L, block(new String[]{"学号"}, data));

        ColumnAnalysisService.ColumnAnalysis column = analysis.columns().get(0);
        assertThat(column.inferredType()).isEqualTo("TEXT");
        assertThat(column.normalizedName()).isEqualTo("学生学号");
        assertThat(column.dictionarySource()).isEqualTo("KB_OVERRIDE");
        assertThat(column.usable()).isTrue();
    }

    /** P1-3：非 ID 组的 KB 覆盖（金额→TEXT/DIM）也必须强制生效。 */
    @Test
    void overrideTypeNonIdIsForced() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        Map<String, Object> override = new LinkedHashMap<>();
        override.put("synonym_norm", "金额");
        override.put("canonical_name", "金额文本");
        override.put("target_type", "TEXT");
        override.put("target_group", "DIM");
        when(jdbc.queryForList(anyString(), any(Object[].class))).thenReturn(List.of(override));
        List<List<Object>> data = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            data.add(List.of(i * 10));
        }

        TableAnalysis analysis = service(jdbc, List.of(), new TableDictionaryProperties())
                .analyze(1L, block(new String[]{"金额"}, data));

        assertThat(analysis.columns().get(0).inferredType()).isEqualTo("TEXT");
        assertThat(analysis.columns().get(0).dictionarySource()).isEqualTo("KB_OVERRIDE");
    }

    /** P1-3：种子 ID 组（学号）遇纯数字样本仍按 TEXT，且可用。 */
    @Test
    void seedIdColumnWithNumericSamplesStaysText() {
        List<List<Object>> data = new ArrayList<>();
        for (int i = 1; i <= 5; i++) {
            data.add(List.of(20260000 + i));
        }

        TableAnalysis analysis = service(jdbc(), List.of(), new TableDictionaryProperties())
                .analyze(1L, block(new String[]{"学号"}, data));

        ColumnAnalysisService.ColumnAnalysis column = analysis.columns().get(0);
        assertThat(column.inferredType()).isEqualTo("TEXT");
        assertThat(column.semanticGroup()).isEqualTo("ID");
        assertThat(column.usable()).isTrue();
    }

    /** P1-1：可用列/待确认列计数驱动表状态。 */
    @Test
    void countsUsableAndReviewColumns() {
        List<List<Object>> data = new ArrayList<>();
        for (int i = 1; i <= 6; i++) {
            data.add(List.of(i % 2 == 0 ? "一班" : "二班", "2026000" + i, i * 100));
        }

        TableAnalysis analysis = service(jdbc(), List.of(), new TableDictionaryProperties())
                .analyze(1L, block(new String[]{"班级", "学号", "金额"}, data));

        assertThat(analysis.usableCount()).isEqualTo(3);
        assertThat(analysis.reviewCount()).isZero();
        assertThat(analysis.needsReview()).isFalse();
    }

    /** P1-4：PII 表头的样例一律 <masked>（学号/客户等）。 */
    @Test
    void piiHeaderSamplesAreFullyMasked() throws Exception {
        TableDictionaryProperties props = new TableDictionaryProperties();
        props.getLlm().setEnabled(true);
        ColumnDictionaryLlmClient client = mock(ColumnDictionaryLlmClient.class);
        when(client.provider()).thenReturn("deepseek");
        when(client.suggest(anyString(), anyList())).thenReturn(
                new ColumnDictionaryLlmClient.Suggestion("x", "TEXT", "TEXT", 0.5));
        List<List<Object>> data = new ArrayList<>();
        data.add(List.of("20260001"));
        data.add(List.of("20260002"));
        TableBlock block = block(new String[]{"账号Z"}, data);

        service(jdbc(), List.of(client), props).analyze(1L, block);

        org.mockito.ArgumentCaptor<List<String>> captor =
                org.mockito.ArgumentCaptor.forClass(List.class);
        verify(client).suggest(eq("账号Z"), captor.capture());
        assertThat(captor.getValue()).allMatch("<masked>"::equals);
    }
}