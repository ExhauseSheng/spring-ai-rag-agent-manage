package com.example.ragagent.manage.admin.table;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.stereotype.Service;

import com.example.ragagent.manage.admin.table.TableCardRepository.StoredColumn;
import com.example.ragagent.manage.admin.table.TableCardRepository.StoredTable;
import com.example.ragagent.manage.admin.table.TableCardRepository.TableMeta;

/**
 * A6 检索实现：向量 topK（候选 4×）+ caption/列名精确加权 + **DB 校验**（kb/status/usable 列）。
 *
 * <p>Milvus 失败或集合未就绪 → 回落 SQL 精确检索（{@code fallback-exact}）；孤儿卡（表已删/不可用）
 * 由 DB 校验丢弃；返回只有元数据，不含样例/行数据。默认关 → 空结果，不 embed。</p>
 */
@Service
public class MilvusTableCardSearchService implements TableSearchService {

    private static final Logger log = LoggerFactory.getLogger(MilvusTableCardSearchService.class);
    /** query 长度上限。 */
    static final int MAX_QUERY_CHARS = 200;
    static final int MAX_TOP_K = 20;

    private final TableCardsProperties props;
    private final TableCardRepository repository;
    private final CardIndex index;
    private final EmbeddingModel embeddingModel;

    public MilvusTableCardSearchService(TableCardsProperties props,
                                        TableCardRepository repository, CardIndex index,
                                        EmbeddingModel embeddingModel) {
        this.props = props;
        this.repository = repository;
        this.index = index;
        this.embeddingModel = embeddingModel;
    }

    @Override
    public boolean isEnabled() {
        return props.isEnabled()
                && !TableCardsProperties.isReservedCollectionName(props.getCollectionName());
    }

    @Override
    public List<TableHit> searchTables(long kbId, String query, int topK) {
        if (!isEnabled()) {
            return List.of();
        }
        String text = query == null ? "" : query.strip();
        if (text.isEmpty() || text.length() > MAX_QUERY_CHARS) {
            return List.of();
        }
        int limit = topK <= 0 ? props.getSearchTopK() : Math.min(topK, MAX_TOP_K);
        limit = Math.max(1, limit);
        Map<Long, Double> scores = new LinkedHashMap<>();
        boolean vectorDone = false;
        if (index.isReady() || index.ensureReady()) {
            try {
                float[] vector = embeddingModel.embed(text);
                int candidates = Math.max(limit, limit * Math.max(1,
                        props.getSearchCandidateFactor()));
                for (CardIndex.Hit hit : index.search(kbId, vector, candidates)) {
                    scores.merge(hit.tableId(), hit.score(), Math::max);
                }
                vectorDone = true;
            } catch (Exception e) {
                log.warn("event=table_search phase=vector kbId={} reason={}", kbId,
                        e.getClass().getSimpleName());
            }
        }
        if (!vectorDone || props.isFallbackExact()) {
            try {
                String normalized = TableDictionaryProperties.normalize(text);
                for (Map.Entry<Long, Double> entry : repository.exactCandidates(kbId, normalized,
                        Math.max(limit * 2, 10)).entrySet()) {
                    scores.merge(entry.getKey(), entry.getValue(), Math::max);
                }
            } catch (Exception e) {
                log.warn("event=table_search phase=exact kbId={} reason={}", kbId,
                        e.getClass().getSimpleName());
            }
        }
        List<TableHit> hits = new ArrayList<>(limit);
        List<Map.Entry<Long, Double>> ordered = new ArrayList<>(scores.entrySet());
        ordered.sort(Comparator.comparingDouble((Map.Entry<Long, Double> e) -> e.getValue())
                .reversed().thenComparingLong(Map.Entry::getKey));
        for (Map.Entry<Long, Double> entry : ordered) {
            if (hits.size() >= limit) {
                break;
            }
            TableMeta meta = repository.findValidTable(entry.getKey(), kbId);
            if (meta == null) {
                continue;   // 孤儿卡/跨 kb/不可用：DB 权威直接丢弃
            }
            List<ColumnSummary> columns = new ArrayList<>();
            for (StoredColumn column : meta.columns()) {
                columns.add(new ColumnSummary(column.colIndex(), column.headerText(),
                        column.normalizedName(), column.inferredType(), column.semanticGroup(),
                        column.needsReview()));
            }
            hits.add(new TableHit(meta.table().tableId(), meta.table().caption(),
                    BigDecimal.valueOf(entry.getValue()).setScale(3, RoundingMode.HALF_UP)
                            .doubleValue(), meta.table().schemaVersion(), columns,
                    meta.table().dataRowCount(), meta.table().sourceRef(),
                    meta.table().sheetName()));
        }
        return hits;
    }
}