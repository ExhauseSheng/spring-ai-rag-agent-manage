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
        Map<Long, Double> scores = repository.exactCandidates(kbId, normalized,
                Math.max(topK * 4, 10));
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
}