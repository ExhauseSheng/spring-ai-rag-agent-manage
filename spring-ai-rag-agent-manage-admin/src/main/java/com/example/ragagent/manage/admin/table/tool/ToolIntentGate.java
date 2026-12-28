package com.example.ragagent.manage.admin.table.tool;

import java.util.ArrayList;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import com.example.ragagent.manage.admin.common.LogSafe;
import com.example.ragagent.manage.admin.retrieval.TableLookupRouter;
import com.example.ragagent.manage.admin.table.TableCardRepository;
import com.example.ragagent.manage.admin.table.TableCardRepository.StoredColumn;
import com.example.ragagent.manage.admin.table.TableCardRepository.StoredTable;
import com.example.ragagent.manage.admin.table.TableSearchService.ColumnSummary;
import com.example.ragagent.manage.admin.table.TableSearchService.TableHit;

/**
 * 规则意图门（设计 §5.1）：决定一个问题走原 RAG 还是 Tool Agent。
 *
 * <p>顺序：开关 → kb allowlist → 无可用表短路 → 产品操作负向 → B1-A 精确查表优先 RAG →
 * 强规则 → 弱规则一次 probe（阈值 0.45 + 实体 token 确认）→ 可选 LLM 分类（最多 1 次）→ 默认 RAG。
 * 全程不读行值、不记问题原文；返回 {@link GateDecision}（meta 只含 route/rule/probeScore/calls/tableIds）。</p>
 */
@Service
public class ToolIntentGate {

    private static final Logger log = LoggerFactory.getLogger(ToolIntentGate.class);

    /** probe 召回候选数（meta 只回 tableId）。 */
    static final int PROBE_TOP_K = 5;
    /** B1-A 的两类路由模式（其余 B1-A 场景不影响工具门）。 */
    static final java.util.Set<String> B1A_PATTERNS = java.util.Set.of(
            TableLookupRouter.PATTERN_EXPLICIT_TABLE,
            TableLookupRouter.PATTERN_NUMBERED_LOOKUP);

    private final TableToolProperties props;
    private final TableCardRepository repository;
    private final TableDiscoveryService discovery;
    private final TableLookupRouter router;
    private final ObjectProvider<ToolIntentClassifier> classifiers;

    public ToolIntentGate(TableToolProperties props, TableCardRepository repository,
                          TableDiscoveryService discovery, TableLookupRouter router,
                          ObjectProvider<ToolIntentClassifier> classifiers) {
        this.props = props;
        this.repository = repository;
        this.discovery = discovery;
        this.router = router;
        this.classifiers = classifiers;
    }

    public GateDecision evaluate(String question, ToolContext ctx) {
        return evaluate(question, ctx, true);
    }

    /** 评测臂：{@code strongRulesEnabled=false} 时只走弱规则+probe（+LLM），用于证明强规则贡献。 */
    GateDecision evaluate(String question, ToolContext ctx, boolean strongRulesEnabled) {
        if (!props.isEnabled()) {
            return GateDecision.rag("disabled", 0, null, List.of());
        }
        if (ctx == null || !props.allowsKb(ctx.kbId())) {
            return GateDecision.rag("kb-not-allowed", 0, null, List.of());
        }
        if (question == null || question.isBlank()) {
            return GateDecision.rag("empty", 0, null, List.of());
        }
        List<StoredTable> usable;
        try {
            usable = repository.findUsableTables(ctx.kbId());
        } catch (RuntimeException e) {
            log.warn("event=tool_gate phase=usable-tables kbId={} reason={}", ctx.kbId(),
                    LogSafe.reason(LogSafe.TOOL_CALL_FAILED, e));
            return GateDecision.rag("tables-unavailable", 0, null, List.of());
        }
        if (usable.isEmpty()) {
            return GateDecision.rag("no-tables", 0, null, List.of());
        }
        if (IntentRuleMatcher.isProductOp(question)) {
            return GateDecision.rag(IntentRuleMatcher.Rule.PRODUCT_OP.wire(), 0, null,
                    List.of());
        }
        if (IntentRuleMatcher.isUsageOp(question)) {
            return GateDecision.rag(IntentRuleMatcher.Rule.USAGE_OP.wire(), 0, null,
                    List.of());
        }
        TableLookupRouter.Route b1a = router == null ? null : router.route(question);
        if (b1a != null && b1a.applied()
                && B1A_PATTERNS.contains(b1a.pattern())) {
            return GateDecision.rag("b1a-" + b1a.pattern(), 0, null, List.of());
        }

        if (strongRulesEnabled) {
            String exactColumn = IntentRuleMatcher.exactLookupColumn(question);
            if (exactColumn != null) {
                // 列存在性只在精确号分支懒加载（避免每个问题都多一次 DB 查询）
                List<StoredColumn> columns = usableColumns(ctx.kbId());
                if (hasColumn(columns, exactColumn)) {
                    return GateDecision.tool(IntentRuleMatcher.Rule.EXACT_LOOKUP.wire(), 0,
                            null, List.of());
                }
            }
            if (matchesTableName(question, usable)) {
                return GateDecision.tool(IntentRuleMatcher.Rule.TABLE_NAME.wire(), 0, null,
                        List.of());
            }
            if (IntentRuleMatcher.hasTableColumn(question)) {
                return GateDecision.tool(IntentRuleMatcher.Rule.TABLE_COLUMN.wire(), 0, null,
                        List.of());
            }
            if (IntentRuleMatcher.hasTableLookup(question)) {
                return GateDecision.tool(IntentRuleMatcher.Rule.TABLE_LOOKUP.wire(), 0, null,
                        List.of());
            }
            if (IntentRuleMatcher.hasTableRef(question)) {
                return GateDecision.tool(IntentRuleMatcher.Rule.TABLE_REF.wire(), 0, null,
                        List.of());
            }
            if (IntentRuleMatcher.hasTableArtifact(question)) {
                return GateDecision.tool(IntentRuleMatcher.Rule.TABLE_ARTIFACT.wire(), 0, null,
                        List.of());
            }
        }

        List<IntentRuleMatcher.Rule> weak = IntentRuleMatcher.weakRules(question);
        if (weak.isEmpty()) {
            return GateDecision.rag("no-rule", 0, null, List.of());
        }
        GateDecision.Probe probe = probe(ctx.kbId(), question);
        if (probe.confirmed()) {
            return GateDecision.tool(weak.get(0).wire(), 1, probe.score(),
                    tableIds(probe.hits()), probe.hits());
        }
        if (props.getIntentLlm().isEnabled()) {
            ToolIntentClassifier classifier = classifiers == null ? null
                    : classifiers.getIfAvailable();
            if (classifier != null && classifier.isEnabled()) {
                ToolIntentClassifier.Verdict verdict = classify(classifier, question, probe);
                if (verdict == ToolIntentClassifier.Verdict.TABLE) {
                    return GateDecision.tool("intent-llm", 1, probe.score(),
                            tableIds(probe.hits()), probe.hits());
                }
            }
        }
        return GateDecision.rag("probe-reject", 1, probe.score(), tableIds(probe.hits()),
                probe.hits());
    }

    private GateDecision.Probe probe(long kbId, String question) {
        List<TableHit> hits;
        try {
            hits = discovery.discover(kbId, question, PROBE_TOP_K);
        } catch (RuntimeException e) {
            log.warn("event=tool_gate phase=probe kbId={} reason={}", kbId,
                    LogSafe.reason(LogSafe.TOOL_CALL_FAILED, e));
            hits = List.of();
        }
        if (hits == null || hits.isEmpty()) {
            return new GateDecision.Probe(0.0, List.of(), false);
        }
        TableHit top = hits.get(0);
        double score = top.score();
        boolean confirmed = score >= props.getProbeThreshold()
                && ProbeConfirmation.confirms(question, top);
        return new GateDecision.Probe(score, List.copyOf(hits), confirmed);
    }

    private ToolIntentClassifier.Verdict classify(ToolIntentClassifier classifier, String question,
                                                  GateDecision.Probe probe) {
        try {
            ToolIntentClassifier.Verdict verdict = classifier.classify(question, probe.hits());
            return verdict == null ? ToolIntentClassifier.Verdict.UNCERTAIN : verdict;
        } catch (RuntimeException e) {
            log.warn("event=tool_gate phase=intent-llm reason={}",
                    LogSafe.reason(LogSafe.TOOL_CALL_FAILED, e));
            return ToolIntentClassifier.Verdict.UNCERTAIN;
        }
    }

    private List<StoredColumn> usableColumns(long kbId) {
        try {
            return repository.findUsableColumns(kbId);
        } catch (RuntimeException e) {
            log.warn("event=tool_gate phase=usable-columns kbId={} reason={}", kbId,
                    LogSafe.reason(LogSafe.TOOL_CALL_FAILED, e));
            return List.of();
        }
    }

    private static boolean hasColumn(List<StoredColumn> columns, String keyword) {
        String target = IntentRuleMatcher.normalize(keyword);
        if (target.isEmpty()) {
            return false;
        }
        for (StoredColumn column : columns) {
            String name = IntentRuleMatcher.normalize(column.normalizedName());
            String header = IntentRuleMatcher.normalize(column.headerText());
            // 容忍 KB override（学号 → 学生学号）：只用于“列是否存在”，不取 colIndex，无注入面
            if (target.equals(name) || target.equals(header)
                    || name.contains(target) || header.contains(target)) {
                return true;
            }
        }
        return false;
    }

    /** 表名规则：问题里出现某张表的 caption（归一化后互相包含）。 */
    private static boolean matchesTableName(String question, List<StoredTable> tables) {
        String q = IntentRuleMatcher.normalize(question);
        for (StoredTable table : tables) {
            String caption = IntentRuleMatcher.normalize(table.caption());
            if (caption.length() >= 2 && q.contains(caption)) {
                return true;
            }
        }
        return false;
    }

    private static List<Long> tableIds(List<TableHit> hits) {
        List<Long> ids = new ArrayList<>(hits == null ? 0 : hits.size());
        if (hits != null) {
            for (TableHit hit : hits) {
                ids.add(hit.tableId());
            }
        }
        return ids;
    }

    /** 供测试：probe 确认逻辑（不含分数阈值）。 */
    static boolean confirmsEntity(String question, TableHit hit) {
        return ProbeConfirmation.confirms(question, hit);
    }

    /** 供测试：把候选列摘要转成名字（无值）。 */
    static List<String> columnNames(TableHit hit) {
        List<String> names = new ArrayList<>();
        for (ColumnSummary column : hit.columns()) {
            names.add(column.headerText());
        }
        return names;
    }
}