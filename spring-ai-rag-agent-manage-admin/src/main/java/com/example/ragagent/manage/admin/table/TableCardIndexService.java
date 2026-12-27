package com.example.ragagent.manage.admin.table;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.stereotype.Service;

import com.example.ragagent.manage.admin.common.LogSafe;
import com.example.ragagent.manage.admin.table.TableCardRepository.StoredColumn;
import com.example.ragagent.manage.admin.table.TableCardRepository.StoredTable;

/**
 * A6/A7 卡片入库编排：build → embed（批量 16）→ upsert（幂等 id=table_id）→ 删旧卡。
 *
 * <p><b>失败策略</b>：任何异常只 warning，不影响文档/表状态（DB 为权威）；Milvus 写入/删除
 * 失败会把 doc 标记进 {@code pendingDocs}，下一次 index/reconcile 重试一次（不承诺强一致）。
 * 默认关：首行返回，不读表/不 embed/不碰 Milvus。</p>
 */
@Service
public class TableCardIndexService {

    private static final Logger log = LoggerFactory.getLogger(TableCardIndexService.class);

    private final TableCardsProperties props;
    private final TableCardRepository repository;
    private final TableCardTextBuilder builder;
    private final CardIndex index;
    private final EmbeddingModel embeddingModel;
    /** docId → kbId：Milvus 写/删失败待对账（reconcile 时重试一次）。 */
    private final Map<Long, Long> pendingDocs = new ConcurrentHashMap<>();

    public TableCardIndexService(TableCardsProperties props, TableCardRepository repository,
                                 TableCardTextBuilder builder, CardIndex index,
                                 EmbeddingModel embeddingModel) {
        this.props = props;
        this.repository = repository;
        this.builder = builder;
        this.index = index;
        this.embeddingModel = embeddingModel;
    }

    public boolean isEnabled() {
        return props.isEnabled()
                && !TableCardsProperties.isReservedCollectionName(props.getCollectionName());
    }

    /** 供测试/排查：待对账 doc 数。 */
    int pendingCount() {
        return pendingDocs.size();
    }

    /** 表落库后：upsert 新卡 + 删该 doc 下不在当前 tableIds 的旧卡。 */
    public void indexDoc(long docId, List<Long> tableIds) {
        if (!isEnabled()) {
            return;
        }
        try {
            if (!index.ensureReady()) {
                markPending(docId);
                return;
            }
            List<StoredTable> tables = repository.findTables(docId, tableIds);
            Map<Long, String> existing = index.versionsByDoc(docId);
            Set<Long> keep = new LinkedHashSet<>();
            List<StoredTable> pendingTables = new ArrayList<>();
            List<String> pendingTexts = new ArrayList<>();
            List<String> pendingVersions = new ArrayList<>();
            for (StoredTable table : tables) {
                List<StoredColumn> columns = repository.findColumns(table.tableId());
                Map<Integer, List<String>> samples = repository.findSamples(table.tableId(),
                        table.headerRowCount(), TableCardTextBuilder.sampleColumns(columns),
                        props.getMaxSamplesPerColumn());
                TableCardTextBuilder.CardText card = builder.build(table, columns, samples);
                if (!card.warnings().isEmpty()) {
                    log.warn("event=table_card docId={} tableId={} buildWarn={}", docId,
                            table.tableId(), card.warnings());
                }
                if (card.usableColumns() == 0 || card.text().isBlank()) {
                    continue;   // 0 可用列不出卡；旧卡随下面 stale 删除
                }
                keep.add(table.tableId());
                if (card.cardVersion().equals(existing.get(table.tableId()))) {
                    continue;   // 同版本跳过 embedding（幂等）
                }
                pendingTables.add(table);
                pendingTexts.add(card.text());
                pendingVersions.add(card.cardVersion());
            }
            boolean ok = embedAndUpsert(pendingTables, pendingTexts, pendingVersions);
            List<Long> stale = new ArrayList<>();
            for (Long cardId : existing.keySet()) {
                if (!keep.contains(cardId)) {
                    stale.add(cardId);
                }
            }
            if (!stale.isEmpty() && !index.deleteByIds(stale)) {
                ok = false;
            }
            if (ok) {
                pendingDocs.remove(docId);
            } else {
                markPending(docId);
            }
        } catch (Exception e) {
            log.warn("event=table_card docId={} phase=index reason={}", docId,
                    LogSafe.reason(LogSafe.TABLE_CARD_FAILED, e));
            markPending(docId);
        }
    }

    /** @return 是否全部写入成功（失败会让调用方标记 reconcile） */
    private boolean embedAndUpsert(List<StoredTable> tables, List<String> texts,
                                   List<String> versions) {
        if (texts.isEmpty()) {
            return true;
        }
        boolean ok = true;
        int batchSize = Math.max(1, props.getEmbedBatchSize());
        for (int from = 0; from < texts.size(); from += batchSize) {
            int to = Math.min(from + batchSize, texts.size());
            List<String> batchTexts = texts.subList(from, to);
            List<float[]> vectors;
            try {
                vectors = embeddingModel.embed(batchTexts);
            } catch (Exception first) {
                try {
                    vectors = embeddingModel.embed(batchTexts);   // 重试 1 次
                } catch (Exception second) {
                    log.warn("event=table_card phase=embed size={} reason={}", batchTexts.size(),
                            LogSafe.reason(LogSafe.TABLE_CARD_FAILED, second));
                    ok = false;
                    continue;
                }
            }
            List<CardIndex.CardRecord> records = new ArrayList<>(batchTexts.size());
            for (int i = 0; i < batchTexts.size(); i++) {
                StoredTable table = tables.get(from + i);
                records.add(new CardIndex.CardRecord(table.tableId(), table.kbId(),
                        table.docId(), table.schemaVersion(), versions.get(from + i),
                        vectors.get(i)));
            }
            if (!index.upsert(records)) {
                ok = false;
                log.warn("event=table_card phase=upsert failed size={}", records.size());
            }
        }
        return ok;
    }

    private void markPending(long docId) {
        long kbId = 0L;
        try {
            StoredTable table = repository.findTableByDoc(docId);
            if (table != null) {
                kbId = table.kbId();
            }
        } catch (Exception ignored) {
            // 记 0 也能被 reconcile-all 兜底
        }
        pendingDocs.put(docId, kbId);
    }

    public void deleteTable(long tableId) {
        if (!isEnabled()) {
            return;
        }
        if (!index.deleteByIds(List.of(tableId))) {
            log.warn("event=table_card tableId={} phase=deleteTable reason=index_failed", tableId);
        }
    }

    public void deleteDoc(long docId) {
        if (!isEnabled()) {
            return;
        }
        if (!index.deleteByDoc(docId)) {
            markPending(docId);
            log.warn("event=table_card docId={} phase=deleteDoc reason=index_failed", docId);
        } else {
            pendingDocs.remove(docId);
        }
    }

    public void deleteKb(long kbId) {
        if (!isEnabled()) {
            return;
        }
        if (!index.deleteByKb(kbId)) {
            log.warn("event=table_card kbId={} phase=deleteKb reason=index_failed", kbId);
        }
    }

    /** 对账：缺卡补、过期 hash 更新、无可用列/已删表删卡；并重试失败过的 doc。不 drop 集合。 */
    public void reconcile(long kbId) {
        if (!isEnabled()) {
            return;
        }
        try {
            if (!index.ensureReady()) {
                return;
            }
            Map<Long, String> existing = index.versionsByKb(kbId);
            Set<Long> keep = new LinkedHashSet<>();
            List<StoredTable> pendingTables = new ArrayList<>();
            List<String> pendingTexts = new ArrayList<>();
            List<String> pendingVersions = new ArrayList<>();
            for (StoredTable table : repository.findUsableTables(kbId)) {
                List<StoredColumn> columns = repository.findColumns(table.tableId());
                Map<Integer, List<String>> samples = repository.findSamples(table.tableId(),
                        table.headerRowCount(), TableCardTextBuilder.sampleColumns(columns),
                        props.getMaxSamplesPerColumn());
                TableCardTextBuilder.CardText card = builder.build(table, columns, samples);
                if (card.usableColumns() == 0 || card.text().isBlank()) {
                    continue;
                }
                keep.add(table.tableId());
                if (card.cardVersion().equals(existing.get(table.tableId()))) {
                    continue;
                }
                pendingTables.add(table);
                pendingTexts.add(card.text());
                pendingVersions.add(card.cardVersion());
            }
            boolean ok = embedAndUpsert(pendingTables, pendingTexts, pendingVersions);
            List<Long> stale = new ArrayList<>();
            for (Long cardId : existing.keySet()) {
                if (!keep.contains(cardId)) {
                    stale.add(cardId);
                }
            }
            if (!stale.isEmpty() && !index.deleteByIds(stale)) {
                ok = false;
            }
            // 失败重试一次：只针对该 kb 的待对账 doc
            List<Long> retryDocs = new ArrayList<>();
            for (Map.Entry<Long, Long> entry : pendingDocs.entrySet()) {
                if (entry.getValue() == 0L || entry.getValue() == kbId) {
                    retryDocs.add(entry.getKey());
                }
            }
            for (Long docId : retryDocs) {
                indexDoc(docId, repository.findTableIdsByDoc(docId));
            }
            log.info("event=table_card phase=reconcile kbId={} usable={} upserted={} deleted={}"
                    + " ok={} retried={}", kbId, keep.size(), pendingTables.size(),
                    stale.size(), ok, retryDocs.size());
        } catch (Exception e) {
            log.warn("event=table_card kbId={} phase=reconcile reason={}", kbId,
                    LogSafe.reason(LogSafe.TABLE_CARD_FAILED, e));
        }
    }

    /**
     * 预览卡片文本（管理员运维/验收用；同样走 PII 规则，不含样例之外的任何内容）。
     * 不可用表/0 可用列 → 空串。
     */
    public String preview(long tableId) {
        if (!isEnabled()) {
            return "";
        }
        try {
            StoredTable table = repository.findTable(tableId);
            if (table == null || !("EXTRACTED".equals(table.status())
                    || "PARTIAL".equals(table.status()))) {
                return "";
            }
            List<StoredColumn> columns = repository.findColumns(tableId);
            Map<Integer, List<String>> samples = repository.findSamples(tableId,
                    table.headerRowCount(), TableCardTextBuilder.sampleColumns(columns),
                    props.getMaxSamplesPerColumn());
            return builder.build(table, columns, samples).text();
        } catch (Exception e) {
            log.warn("event=table_card tableId={} phase=preview reason={}", tableId,
                    LogSafe.reason(LogSafe.TABLE_CARD_FAILED, e));
            return "";
        }
    }
}