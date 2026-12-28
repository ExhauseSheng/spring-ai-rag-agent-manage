package com.example.ragagent.manage.admin.table.tool;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import com.example.ragagent.manage.admin.common.LogSafe;
import com.example.ragagent.manage.admin.table.TableCardRepository;
import com.example.ragagent.manage.admin.table.TableCardRepository.StoredColumn;
import com.example.ragagent.manage.admin.table.TableCardRepository.TableMeta;
import com.example.ragagent.manage.admin.table.TableDictionaryProperties;
import com.example.ragagent.manage.admin.table.TableSearchService;
import com.example.ragagent.manage.admin.table.TableSearchService.ColumnSummary;
import com.example.ragagent.manage.admin.table.TableSearchService.TableHit;

/**
 * 表发现（B2 §1.2）：优先 A6 向量/精确检索；cards 关、失败、空 → **DB 精确 fallback**。
 *
 * <p>只返回当前 kb、EXTRACTED/PARTIAL、≥1 usable 列的表元数据，不含行值；日志只记 kbId/原因码。</p>
 */
@Service
public class TableDiscoveryService {

    private static final Logger log = LoggerFactory.getLogger(TableDiscoveryService.class);

    private final TableSearchService tableSearch;
    private final TableCardRepository repository;

    public TableDiscoveryService(TableSearchService tableSearch, TableCardRepository repository) {
        this.tableSearch = tableSearch;
        this.repository = repository;
    }

    /** 统一入口：异常/空都回落 DB 精确路，绝不把失败抛给调用方。 */
    public List<TableHit> discover(long kbId, String query, int topK) {
        int limit = Math.max(1, topK);
        List<TableHit> hits = List.of();
        try {
            hits = tableSearch.searchTables(kbId, query, limit);
        } catch (Exception e) {
            log.warn("event=table_search phase=service kbId={} reason={}", kbId,
                    LogSafe.reason(LogSafe.TABLE_SEARCH_FAILED, e));
        }
        if (hits != null && !hits.isEmpty()) {
            return hits;
        }
        return exactFallback(kbId, query, limit);
    }

    /** DB 精确回退（caption 归一化 + 列名精确/包含），仍用 DB 权威校验。 */
    public List<TableHit> exactFallback(long kbId, String queryText, int topK) {
        String normalized = TableDictionaryProperties.normalize(queryText);
        Map<Long, Double> scores = new java.util.LinkedHashMap<>(
                repository.exactCandidates(kbId, normalized, Math.max(topK * 4, 10)));
        if (scores.isEmpty()) {
            // 自然问句整句不会等于 caption：「查一年级三班花名册的金额」需按实体片段再查（≤5 个）
            for (String token : entityTokens(queryText)) {
                Map<Long, Double> byToken = repository.exactCandidates(kbId, token,
                        Math.max(topK * 2, 6));
                byToken.forEach((id, score) -> scores.merge(id, score, Math::max));
                if (scores.size() >= topK) {
                    break;
                }
            }
        }
        List<Map.Entry<Long, Double>> ordered = new ArrayList<>(scores.entrySet());
        ordered.sort(Comparator.comparingDouble((Map.Entry<Long, Double> e) -> e.getValue())
                .reversed().thenComparingLong(Map.Entry::getKey));
        List<TableHit> hits = new ArrayList<>(topK);
        for (Map.Entry<Long, Double> entry : ordered) {
            if (hits.size() >= topK) {
                break;
            }
            TableMeta meta = repository.findValidTable(entry.getKey(), kbId);
            if (meta == null) {
                continue;
            }
            List<ColumnSummary> columns = new ArrayList<>();
            for (StoredColumn column : meta.columns()) {
                columns.add(new ColumnSummary(column.colIndex(), column.headerText(),
                        column.normalizedName(), column.inferredType(),
                        column.semanticGroup(), column.needsReview()));
            }
            hits.add(new TableHit(meta.table().tableId(), meta.table().caption(),
                    entry.getValue(), meta.table().schemaVersion(), columns,
                    meta.table().dataRowCount(), meta.table().sourceRef(),
                    meta.table().sheetName()));
        }
        return hits;
    }

    /** 问句 → 实体片段：先按疑问/聚合/操作词切段（保序），不足再退回 3–8 字窗口；最多 5 个。 */
    static List<String> entityTokens(String queryText) {
        String q = IntentRuleMatcher.normalize(queryText);
        List<String> tokens = new ArrayList<>();
        String stripped = q.replaceAll("查|请|帮我|帮忙|看一下|看看|一下|的|里|中|内|是多少|多少|"
                + "几个人|几个|几条|几行|几笔|几项|最高|最低|最多|最少|最大|最小|平均|合计|"
                + "总计|总和|汇总|统计|列出|列举|有哪些|哪些|不同|去重|唯一|所有|全部|一共|有|"
                + "金额|数量|个数|人数|总数|总量|共计|前[0-9]+", "#");
        for (String part : stripped.split("#+")) {
            String token = part.strip();
            if (token.length() >= 2 && token.length() <= 64 && !tokens.contains(token)) {
                tokens.add(token);
            }
            if (tokens.size() >= 5) {
                return tokens;
            }
        }
        java.util.regex.Matcher han = java.util.regex.Pattern.compile("\\p{IsHan}+").matcher(q);
        while (han.find() && tokens.size() < 5) {
            String run = han.group();
            int max = Math.min(8, run.length());
            for (int len = max; len >= 3 && tokens.size() < 5; len--) {
                for (int start = 0; start + len <= run.length() && tokens.size() < 5; start++) {
                    String token = run.substring(start, start + len);
                    if (!tokens.contains(token)) {
                        tokens.add(token);
                    }
                }
            }
        }
        java.util.regex.Matcher word = java.util.regex.Pattern.compile("[a-zA-Z0-9]{2,}")
                .matcher(q);
        while (word.find() && tokens.size() < 5) {
            String token = word.group();
            if (!tokens.contains(token)) {
                tokens.add(token);
            }
        }
        return tokens;
    }
}