package com.example.ragagent.manage.admin.table.tool;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import com.example.ragagent.manage.admin.retrieval.TableLookupRouter;
import com.example.ragagent.manage.admin.table.TableCardRepository;
import com.example.ragagent.manage.admin.table.TableCardRepository.StoredColumn;
import com.example.ragagent.manage.admin.table.TableCardRepository.StoredTable;
import com.example.ragagent.manage.admin.table.TableCardRepository.TableMeta;
import com.example.ragagent.manage.admin.table.TableSearchService;
import com.example.ragagent.manage.admin.table.TableSearchService.ColumnSummary;
import com.example.ragagent.manage.admin.table.TableSearchService.TableHit;

/**
 * B2 意图门（设计 §5）：60 表题 / 20 普通题矩阵、无表短路、B1-A 优先、probe 阈值/短词、
 * LLM 默认关与最多 1 次、默认关零动作、meta 字段。
 */
class ToolIntentGateTest {

    private static final long KB = 1L;
    private static final long TABLE_ID = 1001L;
    private static final String CAPTION = "一年级三班花名册";

    private final TableToolProperties props = enabledProps();
    private final TableCardRepository repository = mock(TableCardRepository.class);
    private final TableSearchService search = mock(TableSearchService.class);
    private final TableLookupRouter router = mock(TableLookupRouter.class);
    private final ToolIntentClassifier classifier = mock(ToolIntentClassifier.class);

    // ===== 60 表题 / 20 普通题矩阵 =====

    @Test
    void sixtyTableQuestionsRouteToToolOrProbe() {
        givenKbWithRoster();
        ToolIntentGate gate = gate(notRouted(), null);

        Set<String> strong = Set.of("TABLE_REF", "TABLE_ARTIFACT", "TABLE_NAME",
                "EXACT_LOOKUP", "TABLE_COLUMN", "TABLE_LOOKUP");
        Set<String> weak = Set.of("TABLE_COUNT", "TABLE_AGG", "TABLE_RANK", "TABLE_ENUM");

        for (String question : strongQuestions()) {
            GateDecision decision = gate.evaluate(question, ctx());
            assertThat(decision.isTool()).as(question).isTrue();
            assertThat(strong).as(question).contains(decision.rule());
            assertThat(decision.calls()).as(question).isZero();
        }
        for (String question : weakQuestions()) {
            GateDecision decision = gate.evaluate(question, ctx());
            assertThat(decision.isTool()).as(question).isTrue();
            assertThat(weak).as(question).contains(decision.rule());
            assertThat(decision.calls()).as(question).isEqualTo(1);
            assertThat(decision.probeScore()).as(question).isEqualTo(0.9);
            // S2.1 P2-3：probe 命中必须随 decision 带出，供单轮候选注入复用
            assertThat(decision.candidates()).as(question).isNotEmpty();
        }
        assertThat(strongQuestions()).hasSize(38);
        assertThat(weakQuestions()).hasSize(22);
    }

    @Test
    void thirtyFourNormalQuestionsFallBackToRag() {
        givenKbWithRoster();
        ToolIntentGate gate = gate(notRouted(), null);

        for (String question : normalQuestions()) {
            GateDecision decision = gate.evaluate(question, ctx());
            assertThat(decision.isTool()).as(question).isFalse();
            assertThat(decision.route()).as(question).isEqualTo(GateDecision.Route.RAG);
            assertThat(decision.calls()).as(question).isBetween(0, 1);
        }
        assertThat(normalQuestions()).hasSize(34);
    }

    /** 复审 §1 的 14 条负例必须 0 进 TOOL（允许 probe 后 RAG）。 */
    @Test
    void fourteenUsageNegativesNeverEnterTool() {
        givenKbWithRoster();
        ToolIntentGate gate = gate(notRouted(), null);

        int toolHits = 0;
        for (String question : usageNegativeQuestions()) {
            GateDecision decision = gate.evaluate(question, ctx());
            if (decision.isTool()) {
                toolHits++;
            }
            assertThat(decision.route()).as(question).isEqualTo(GateDecision.Route.RAG);
        }
        assertThat(toolHits).isZero();
        assertThat(usageNegativeQuestions()).hasSize(14);
    }

    // ===== B1-A 优先级 =====

    @Test
    void b1aExplicitTableAndNumberedLookupRouteToRag() {
        givenKbWithRoster();
        ToolLookupStub stub = new ToolLookupStub();
        ToolIntentGate gate = new ToolIntentGate(props, repository,
                new TableDiscoveryService(search, repository), stub.router, provider(null));

        GateDecision explicit = gate.evaluate("给我答案速查表", ctx());
        assertThat(explicit.isTool()).isFalse();
        assertThat(explicit.rule()).isEqualTo("b1a-explicit-table");

        GateDecision numbered = gate.evaluate("第 3 题答案是什么", ctx());
        assertThat(numbered.isTool()).isFalse();
        assertThat(numbered.rule()).isEqualTo("b1a-numbered-question+lookup-word");
    }

    @Test
    void b1aDoesNotSwallowCountQuestion() {
        givenKbWithRoster();
        ToolIntentGate gate = gate(notRouted(), null);

        GateDecision decision = gate.evaluate("一年级三班有多少人", ctx());
        assertThat(decision.isTool()).isTrue();
        assertThat(decision.rule()).isEqualTo("TABLE_COUNT");
    }

    @Test
    void tableRouteDisabledStillAllowsToolForNumberedLookup() {
        givenKbWithRoster();
        ToolIntentGate gate = gate(notRouted(), null);

        GateDecision decision = gate.evaluate("第 3 题答案是什么", ctx());
        assertThat(decision.isTool()).isTrue();
        assertThat(decision.rule()).isEqualTo("TABLE_LOOKUP");
    }

    // ===== probe 阈值 / 短词 / 回落 =====

    @Test
    void probeBelowThresholdFallsBackToRag() {
        givenKbWithRoster(0.44);
        ToolIntentGate gate = gate(notRouted(), null);

        GateDecision decision = gate.evaluate("一年级三班有多少人", ctx());
        assertThat(decision.isTool()).isFalse();
        assertThat(decision.rule()).isEqualTo("probe-reject");
        assertThat(decision.probeScore()).isEqualTo(0.44);
        assertThat(decision.calls()).isEqualTo(1);
    }

    @Test
    void highScoreWithoutEntityOverlapFallsBackToRag() {
        givenKbWithRoster(0.9);
        ToolIntentGate gate = gate(notRouted(), null);

        GateDecision decision = gate.evaluate("一共有多少人", ctx());
        assertThat(decision.isTool()).isFalse();
        assertThat(decision.rule()).isEqualTo("probe-reject");
    }

    /**
     * 组长裁定（2026-12-28）：保持严格——2 字短实体不单独确认，「三班有多少人」仍 RAG；
     * 只有列名精确/包含（金额/学号）才确认。短实体交给后续 C 多轮会话补全。
     */
    @Test
    void twoCharShortTokenStaysRagUnlessColumnExactMatch() {
        givenKbWithRoster(0.9);
        ToolIntentGate gate = gate(notRouted(), null);

        GateDecision shortToken = gate.evaluate("三班有多少人", ctx());
        assertThat(shortToken.isTool()).isFalse();
        assertThat(shortToken.rule()).isEqualTo("probe-reject");

        GateDecision columnExact = gate.evaluate("金额最高的是谁", ctx());
        assertThat(columnExact.isTool()).isTrue();
        assertThat(columnExact.rule()).isEqualTo("TABLE_RANK");
    }

    @Test
    void exactLookupToleratesKbOverrideNormalizedName() {
        givenKbWithRoster();
        ToolIntentGate gate = gate(notRouted(), null);

        // rosterColumns 里 学号 的 normalized_name 是「学生学号」（KB override 形态）
        GateDecision decision = gate.evaluate("学号 003 是谁", ctx());
        assertThat(decision.isTool()).isTrue();
        assertThat(decision.rule()).isEqualTo("EXACT_LOOKUP");
    }

    @Test
    void usableColumnsQueriedOnlyForExactLookup() {
        givenKbWithRoster();
        ToolIntentGate gate = gate(notRouted(), null);

        GateDecision strong = gate.evaluate("这张表一共几行", ctx());
        assertThat(strong.isTool()).isTrue();
        verify(repository, never()).findUsableColumns(anyLong());

        GateDecision exact = gate.evaluate("学号 003 是谁", ctx());
        assertThat(exact.isTool()).isTrue();
        verify(repository).findUsableColumns(KB);
    }

    @Test
    void searchServiceFailureFallsBackToDbExact() {
        StoredTable table = rosterTable();
        when(repository.findUsableTables(KB)).thenReturn(List.of(table));
        when(repository.findUsableColumns(KB)).thenReturn(rosterColumns());
        when(search.searchTables(anyLong(), anyString(), anyInt()))
                .thenThrow(new IllegalStateException("milvus down"));
        when(repository.exactCandidates(anyLong(), anyString(), anyInt()))
                .thenReturn(Map.of(TABLE_ID, 0.85));
        when(repository.findValidTable(TABLE_ID, KB))
                .thenReturn(new TableMeta(table, rosterColumns()));
        ToolIntentGate gate = gate(notRouted(), null);

        GateDecision decision = gate.evaluate("一年级三班有多少人", ctx());
        assertThat(decision.isTool()).isTrue();
        assertThat(decision.probeScore()).isEqualTo(0.85);
    }

    // ===== LLM 分类器 =====

    @Test
    void intentLlmDisabledByDefaultNeverCallsClassifier() {
        givenKbWithRosterNoOverlap();
        when(classifier.isEnabled()).thenReturn(true);
        when(classifier.classify(anyString(), anyList()))
                .thenReturn(ToolIntentClassifier.Verdict.TABLE);
        ToolIntentGate gate = gate(notRouted(), classifier);

        GateDecision decision = gate.evaluate("一年级三班有多少人", ctx());
        assertThat(decision.isTool()).isFalse();
        verify(classifier, never()).classify(anyString(), anyList());
    }

    @Test
    void intentLlmRunsAtMostOnceAfterProbeReject() {
        givenKbWithRosterNoOverlap();
        props.getIntentLlm().setEnabled(true);
        when(classifier.isEnabled()).thenReturn(true);
        when(classifier.classify(anyString(), anyList()))
                .thenReturn(ToolIntentClassifier.Verdict.TABLE);
        ToolIntentGate gate = gate(notRouted(), classifier);

        GateDecision decision = gate.evaluate("一年级三班有多少人", ctx());
        assertThat(decision.isTool()).isTrue();
        assertThat(decision.rule()).isEqualTo("intent-llm");
        assertThat(decision.calls()).isEqualTo(1);
        verify(classifier).classify(anyString(), anyList());
    }

    @Test
    void intentLlmNotTableKeepsRag() {
        givenKbWithRosterNoOverlap();
        props.getIntentLlm().setEnabled(true);
        when(classifier.isEnabled()).thenReturn(true);
        when(classifier.classify(anyString(), anyList()))
                .thenReturn(ToolIntentClassifier.Verdict.NOT_TABLE);
        ToolIntentGate gate = gate(notRouted(), classifier);

        GateDecision decision = gate.evaluate("一年级三班有多少人", ctx());
        assertThat(decision.isTool()).isFalse();
        assertThat(decision.rule()).isEqualTo("probe-reject");
    }

    // ===== 默认关 / 无表 / meta =====

    @Test
    void defaultOffAndKbNotAllowedAreZeroInteraction() {
        props.setEnabled(false);
        ToolIntentGate gate = gate(notRouted(), classifier);

        GateDecision disabled = gate.evaluate("一年级三班有多少人", ctx());
        assertThat(disabled.isTool()).isFalse();
        assertThat(disabled.rule()).isEqualTo("disabled");
        verifyNoInteractions(repository, search, classifier);

        TableToolProperties allowed = enabledProps();
        TableToolProperties notAllowed = new TableToolProperties();
        notAllowed.setEnabled(true);
        notAllowed.setKbAllowlist(List.of(2L));
        ToolIntentGate denied = new ToolIntentGate(notAllowed, repository,
                new TableDiscoveryService(search, repository), router, provider(classifier));
        GateDecision kbDenied = denied.evaluate("一年级三班有多少人", ctx());
        assertThat(kbDenied.rule()).isEqualTo("kb-not-allowed");
        verifyNoInteractions(repository, search);
        assertThat(allowed.allowsKb(KB)).isTrue();
    }

    @Test
    void noUsableTablesShortCircuitsWithoutProbe() {
        when(repository.findUsableTables(KB)).thenReturn(List.of());
        ToolIntentGate gate = gate(notRouted(), classifier);

        GateDecision decision = gate.evaluate("一年级三班有多少人", ctx());
        assertThat(decision.isTool()).isFalse();
        assertThat(decision.rule()).isEqualTo("no-tables");
        assertThat(decision.calls()).isZero();
        verifyNoInteractions(search);
    }

    @Test
    void productOperationNeverEntersToolPath() {
        givenKbWithRoster();
        ToolIntentGate gate = gate(notRouted(), null);

        for (String question : List.of("表格数据怎么导出？", "怎么上传表格", "表格模板怎么配置")) {
            GateDecision decision = gate.evaluate(question, ctx());
            assertThat(decision.isTool()).as(question).isFalse();
            assertThat(decision.rule()).as(question).isEqualTo("PRODUCT_OP");
        }
    }

    @Test
    void metaCarriesOnlyRoutingFields() {
        givenKbWithRoster();
        ToolIntentGate gate = gate(notRouted(), null);

        Map<String, Object> meta = gate.evaluate("一年级三班有多少人", ctx()).toMeta();
        assertThat(meta).containsEntry("route", "tool")
                .containsEntry("rule", "TABLE_COUNT")
                .containsEntry("calls", 1)
                .containsEntry("probeScore", 0.9);
        assertThat(meta.get("tableIds")).isEqualTo(List.of("1001"));
        assertThat(meta).doesNotContainKeys("question", "args", "data", "content");
    }

    // ===== fixtures =====

    private static TableToolProperties enabledProps() {
        TableToolProperties properties = new TableToolProperties();
        properties.setEnabled(true);
        properties.setKbAllowlist(List.of(KB));
        return properties;
    }

    private ToolContext ctx() {
        return new ToolContext(KB, 7L, "s1");
    }

    private ToolIntentGate gate(TableLookupRouter routing, ToolIntentClassifier clf) {
        return new ToolIntentGate(props, repository,
                new TableDiscoveryService(search, repository), routing, provider(clf));
    }

    @SuppressWarnings("unchecked")
    private static ObjectProvider<ToolIntentClassifier> provider(ToolIntentClassifier clf) {
        ObjectProvider<ToolIntentClassifier> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(clf);
        return provider;
    }

    private static TableLookupRouter notRouted() {
        TableLookupRouter routing = mock(TableLookupRouter.class);
        when(routing.route(anyString())).thenReturn(new TableLookupRouter.Route(false, null));
        return routing;
    }

    private void givenKbWithRoster() {
        givenKbWithRoster(0.9);
    }

    private void givenKbWithRoster(double score) {
        StoredTable table = rosterTable();
        when(repository.findUsableTables(KB)).thenReturn(List.of(table));
        when(repository.findUsableColumns(KB)).thenReturn(rosterColumns());
        when(search.searchTables(anyLong(), anyString(), anyInt()))
                .thenReturn(List.of(hit(score)));
    }

    /** 高分但候选与问题没有实体重叠（用于 LLM 分支）。 */
    private void givenKbWithRosterNoOverlap() {
        when(repository.findUsableTables(KB)).thenReturn(List.of(rosterTable()));
        when(repository.findUsableColumns(KB)).thenReturn(rosterColumns());
        TableHit unrelated = new TableHit(1001L, "员工考勤表", 0.9, 1,
                List.of(new ColumnSummary(0, "部门", "部门", "TEXT", "DIM", false),
                        new ColumnSummary(1, "工号", "工号", "TEXT", "ID", false)),
                10, null, null);
        when(search.searchTables(anyLong(), anyString(), anyInt())).thenReturn(List.of(unrelated));
    }

    private static StoredTable rosterTable() {
        return new StoredTable(TABLE_ID, KB, 1L, CAPTION, null, null, 1, 4, "EXTRACTED", 1);
    }

    private static List<StoredColumn> rosterColumns() {
        List<StoredColumn> columns = new ArrayList<>();
        String[][] names = {{"班级", "班级", "TEXT"}, {"姓名", "姓名", "TEXT"},
                {"学生学号", "学生学号", "TEXT"}, {"工号", "工号", "TEXT"}, {"编号", "编号", "TEXT"},
                {"手机号", "手机号", "TEXT"}, {"订单号", "订单号", "TEXT"},
                {"邮箱", "邮箱", "TEXT"}, {"金额", "金额", "MONEY"}, {"日期", "日期", "DATE"}};
        for (int i = 0; i < names.length; i++) {
            columns.add(new StoredColumn(i, names[i][0], names[i][1], names[i][2], "DIM",
                    false));
        }
        return columns;
    }

    private static TableHit hit(double score) {
        List<ColumnSummary> columns = new ArrayList<>();
        for (StoredColumn column : rosterColumns()) {
            columns.add(new ColumnSummary(column.colIndex(), column.headerText(),
                    column.normalizedName(), column.inferredType(), column.semanticGroup(),
                    false));
        }
        return new TableHit(TABLE_ID, CAPTION, score, 1, columns, 4, null, null);
    }

    private static List<TableHit> anyListOfHits() {
        return anyList();
    }

    private static List<String> strongQuestions() {
        return List.of(
                "上表中金额大于100的行", "这张表一共几行", "该表的金额合计是多少",
                "表格里有哪些列", "表里学号003是谁", "这张表格的日期列",
                "花名册", "清单", "明细", "报表", "台账", "统计表", "客户名单", "名单表",
                "查一年级三班花名册的金额", "一年级三班花名册里张三的学号",
                "一年级三班花名册有哪些列", "一年级三班花名册金额最高的人",
                "一年级三班花名册的日期范围", "一年级三班花名册总金额",
                "学号 003 是谁", "工号 A-102 的姓名", "编号 A-102 的客户名",
                "手机号 13800138000 是谁", "订单号 2024001 的金额", "邮箱 a@b.com 的人",
                "有哪些列", "表头是什么", "字段有哪些", "哪一列是金额", "这张表的标题是什么",
                "第3题答案", "第 2 题答案是什么", "第4题选项", "速查表第5题", "第6题答案是",
                "第7题答案选什么", "速查表");
    }

    private static List<String> weakQuestions() {
        return List.of(
                "一年级三班有多少人", "一年级三班有几个人", "一年级三班有多少条",
                "一年级三班有多少笔", "一年级三班总数", "一年级三班总量",
                "一年级三班共计", "统计一年级三班人数",
                "一年级三班平均金额", "一年级三班金额总和", "一年级三班合计",
                "一年级三班最大金额", "一年级三班占比",
                "一年级三班金额最高", "一年级三班金额最低", "一年级三班金额最多",
                "一年级三班金额最少", "一年级三班金额前3",
                "一年级三班有哪些班级", "一年级三班列出所有班级",
                "一年级三班不同班级", "一年级三班去重班级");
    }

    private static List<String> normalQuestions() {
        List<String> questions = new ArrayList<>(List.of(
                "RAG 系统如何工作？", "介绍一下珀金", "DeepSeek 有多少参数？",
                "今天天气如何", "怎么上传文件", "表格数据怎么导出？",
                "如何删除知识库", "第 2 题怎么算？", "珀金的妻子是谁？",
                "量子计算的主要观点", "如何修改知识库权限", "表格模板怎么配置",
                "导入 Excel 的步骤", "重建索引要多久", "设置里怎么改分块大小",
                "导出问答记录", "删除文档会怎样", "系统支持哪些文件格式",
                "有多少用户在使用", "介绍一下这个系统"));
        questions.addAll(usageNegativeQuestions());
        return List.copyOf(questions);
    }

    /** 复审 §1 的 14 条真实普通负例（都不得直接进 TOOL）。 */
    private static List<String> usageNegativeQuestions() {
        return List.of(
                "文档标题是什么", "列车时刻表在哪里看", "列表怎么排序", "标题怎么写",
                "字段是什么", "表格怎么用", "明细怎么填", "清单模板下载",
                "这份清单是什么", "统计报表怎么做", "明细表如何填写", "表头怎么设置",
                "报表怎么导出", "表格数据怎么导入");
    }

    /** 可编程 B1-A 路由桩。 */
    private static final class ToolLookupStub {
        private final TableLookupRouter router = mock(TableLookupRouter.class);

        private ToolLookupStub() {
            when(router.route(org.mockito.ArgumentMatchers.anyString()))
                    .thenReturn(new TableLookupRouter.Route(false, null));
            when(router.route("给我答案速查表"))
                    .thenReturn(new TableLookupRouter.Route(true,
                            TableLookupRouter.PATTERN_EXPLICIT_TABLE));
            when(router.route("第 3 题答案是什么"))
                    .thenReturn(new TableLookupRouter.Route(true,
                            TableLookupRouter.PATTERN_NUMBERED_LOOKUP));
        }
    }
}