package com.example.ragagent.manage.admin.table;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import io.milvus.v2.client.MilvusClientV2;
import io.milvus.v2.common.DataType;
import io.milvus.v2.common.IndexParam;
import io.milvus.v2.service.collection.request.AddFieldReq;
import io.milvus.v2.service.collection.request.CreateCollectionReq;
import io.milvus.v2.service.collection.request.HasCollectionReq;
import io.milvus.v2.service.collection.request.LoadCollectionReq;
import io.milvus.v2.service.vector.request.DeleteReq;
import io.milvus.v2.service.vector.request.QueryReq;
import io.milvus.v2.service.vector.request.SearchReq;
import io.milvus.v2.service.vector.request.UpsertReq;
import io.milvus.v2.service.vector.request.data.FloatVec;
import io.milvus.v2.service.vector.response.QueryResp;
import io.milvus.v2.service.vector.response.SearchResp;

/**
 * A6 卡片索引（Milvus，独立集合 {@code kb_table_cards}）。
 *
 * <p><b>隔离红线（P1）</b>：本类只操作 {@code app.table.cards.collection-name}；名字命中
 * {@code kb_chunks*} 保留前缀（或空名）时**直接禁用卡片**（ready=false，永不 upsert/delete/search），
 * 任何路径都不 drop 集合。</p>
 *
 * <p><b>可恢复性（P2）</b>：ensureReady 失败不永久禁用，按 {@code retry-cooldown-ms} 冷却重试；
 * 既有集合会校验必要字段与向量维度，不匹配 → 禁用（不自动 drop/重建）。upsert/delete 返回
 * 是否成功，调用方据此标记 reconcile。</p>
 */
@Service
public class MilvusCardIndex implements CardIndex {

    private static final Logger log = LoggerFactory.getLogger(MilvusCardIndex.class);
    static final String FIELD_ID = "id";
    static final String FIELD_KB = "kb_id";
    static final String FIELD_DOC = "doc_id";
    static final String FIELD_TABLE = "table_id";
    static final String FIELD_SCHEMA = "schema_version";
    static final String FIELD_CARD = "card_version";
    static final String FIELD_VECTOR = "embedding";

    private final MilvusClientV2 client;
    private final TableCardsProperties props;
    private final java.util.concurrent.atomic.AtomicBoolean ready =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    private final java.util.concurrent.atomic.AtomicBoolean blocked =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    private final Object initLock = new Object();
    private volatile long nextRetryAtMs;

    public MilvusCardIndex(MilvusClientV2 client, TableCardsProperties props) {
        this.client = client;
        this.props = props;
    }

    @Override
    public boolean isReady() {
        return ready.get();
    }

    private boolean guardCollection() {
        if (TableCardsProperties.isReservedCollectionName(props.getCollectionName())) {
            if (blocked.compareAndSet(false, true)) {
                log.error("表卡片集合名命中保留前缀（拒绝卡片写入；请改 app.table.cards.collection-name）"
                        + " collection={}", props.getCollectionName());
            }
            return false;
        }
        return true;
    }

    @Override
    public boolean ensureReady() {
        if (!props.isEnabled() || !guardCollection()) {
            return false;
        }
        if (ready.get()) {
            return true;
        }
        synchronized (initLock) {
            if (ready.get()) {
                return true;
            }
            long now = System.currentTimeMillis();
            if (now < nextRetryAtMs) {
                return false;
            }
            try {
                String collection = props.getCollectionName();
                if (Boolean.TRUE.equals(client.hasCollection(HasCollectionReq.builder()
                        .collectionName(collection).build()))) {
                    client.loadCollection(LoadCollectionReq.builder()
                            .collectionName(collection).build());
                    validateSchema(collection);
                    ready.set(true);
                    log.info("表卡片集合已存在并加载 collection={}", collection);
                    return true;
                }
                createCollection(collection);
                ready.set(true);
                return true;
            } catch (Exception e) {
                nextRetryAtMs = System.currentTimeMillis()
                        + Math.max(1L, props.getRetryCooldownMs());
                ready.set(false);
                log.warn("表卡片集合创建/加载失败（{})，{}ms 后重试；期间检索回落 SQL collection={}",
                        e.getClass().getSimpleName(), props.getRetryCooldownMs(),
                        props.getCollectionName());
                return false;
            }
        }
    }

    private void createCollection(String collection) {
        CreateCollectionReq.CollectionSchema schema =
                CreateCollectionReq.CollectionSchema.builder().build();
        schema.addField(AddFieldReq.builder().fieldName(FIELD_ID)
                .dataType(DataType.Int64).isPrimaryKey(Boolean.TRUE).build());
        schema.addField(AddFieldReq.builder().fieldName(FIELD_KB)
                .dataType(DataType.VarChar).maxLength(64).build());
        schema.addField(AddFieldReq.builder().fieldName(FIELD_DOC)
                .dataType(DataType.VarChar).maxLength(64).build());
        schema.addField(AddFieldReq.builder().fieldName(FIELD_TABLE)
                .dataType(DataType.Int64).build());
        schema.addField(AddFieldReq.builder().fieldName(FIELD_SCHEMA)
                .dataType(DataType.Int32).build());
        schema.addField(AddFieldReq.builder().fieldName(FIELD_CARD)
                .dataType(DataType.VarChar).maxLength(64).build());
        schema.addField(AddFieldReq.builder().fieldName(FIELD_VECTOR)
                .dataType(DataType.FloatVector).dimension(props.getDimension()).build());
        List<IndexParam> indexes = List.of(IndexParam.builder()
                .fieldName(FIELD_VECTOR)
                .indexType(IndexParam.IndexType.AUTOINDEX)
                .metricType(IndexParam.MetricType.COSINE).build());
        client.createCollection(CreateCollectionReq.builder()
                .collectionName(collection).collectionSchema(schema)
                .indexParams(indexes).build());
        client.loadCollection(LoadCollectionReq.builder()
                .collectionName(collection).build());
        log.info("表卡片集合已创建并加载 collection={} dim={}", collection,
                props.getDimension());
    }

    /** 既有集合校验：必要字段齐全 + 向量维度一致；不匹配 → 抛错（上层禁用，不 drop）。 */
    private void validateSchema(String collection) {
        QueryResp resp = client.query(QueryReq.builder().collectionName(collection)
                .filter(FIELD_ID + " >= 0")
                .outputFields(List.of(FIELD_ID, FIELD_KB, FIELD_DOC, FIELD_TABLE,
                        FIELD_SCHEMA, FIELD_CARD, FIELD_VECTOR))
                .limit(1).build());
        List<QueryResp.QueryResult> results = resp == null ? List.of()
                : resp.getQueryResults() == null ? List.of() : resp.getQueryResults();
        if (results.isEmpty()) {
            return;   // 空集合无法验维度；字段由首次 upsert 兜底
        }
        Map<String, Object> entity = results.get(0).getEntity();
        for (String field : List.of(FIELD_ID, FIELD_KB, FIELD_DOC, FIELD_TABLE,
                FIELD_SCHEMA, FIELD_CARD, FIELD_VECTOR)) {
            if (entity == null || !entity.containsKey(field)) {
                throw new IllegalStateException("schema-missing-field");
            }
        }
        int dim = dimensionOf(entity.get(FIELD_VECTOR));
        if (dim > 0 && dim != props.getDimension()) {
            throw new IllegalStateException("schema-dim-mismatch");
        }
    }

    private static int dimensionOf(Object value) {
        if (value instanceof List<?> list) {
            return list.size();
        }
        if (value instanceof float[] floats) {
            return floats.length;
        }
        if (value instanceof double[] doubles) {
            return doubles.length;
        }
        return -1;
    }

    @Override
    public boolean upsert(List<CardRecord> cards) {
        if (!ensureReady() || cards == null || cards.isEmpty()) {
            return false;
        }
        try {
            List<JsonObject> data = new ArrayList<>(cards.size());
            for (CardRecord card : cards) {
                JsonObject row = new JsonObject();
                row.addProperty(FIELD_ID, card.tableId());
                row.addProperty(FIELD_KB, String.valueOf(card.kbId()));
                row.addProperty(FIELD_DOC, String.valueOf(card.docId()));
                row.addProperty(FIELD_TABLE, card.tableId());
                row.addProperty(FIELD_SCHEMA, card.schemaVersion());
                row.addProperty(FIELD_CARD, card.cardVersion());
                JsonArray vector = new JsonArray(card.embedding().length);
                for (float value : card.embedding()) {
                    vector.add(value);
                }
                row.add(FIELD_VECTOR, vector);
                data.add(row);
            }
            client.upsert(UpsertReq.builder().collectionName(props.getCollectionName())
                    .data(data).build());
            return true;
        } catch (Exception e) {
            log.warn("表卡片写入失败 size={} reason={}", cards.size(),
                    e.getClass().getSimpleName());
            return false;
        }
    }

    @Override
    public boolean deleteByDoc(long docId) {
        return deleteByFilter(FIELD_DOC, docId);
    }

    @Override
    public boolean deleteByKb(long kbId) {
        return deleteByFilter(FIELD_KB, kbId);
    }

    private boolean deleteByFilter(String field, long value) {
        if (!ensureReady()) {
            return false;
        }
        try {
            client.delete(DeleteReq.builder().collectionName(props.getCollectionName())
                    .filter(field + " == \"" + value + "\"").build());
            return true;
        } catch (Exception e) {
            log.warn("表卡片删除失败 field={} value={} reason={}", field, value,
                    e.getClass().getSimpleName());
            return false;
        }
    }

    @Override
    public boolean deleteByIds(List<Long> tableIds) {
        if (!ensureReady() || tableIds == null || tableIds.isEmpty()) {
            return false;
        }
        try {
            client.delete(DeleteReq.builder().collectionName(props.getCollectionName())
                    .ids(new ArrayList<Object>(tableIds)).build());
            return true;
        } catch (Exception e) {
            log.warn("表卡片按 id 删除失败 size={} reason={}", tableIds.size(),
                    e.getClass().getSimpleName());
            return false;
        }
    }

    @Override
    public Map<Long, String> versionsByDoc(long docId) {
        return versions(FIELD_DOC, docId);
    }

    @Override
    public Map<Long, String> versionsByKb(long kbId) {
        return versions(FIELD_KB, kbId);
    }

    private Map<Long, String> versions(String field, long value) {
        Map<Long, String> versions = new LinkedHashMap<>();
        if (!ensureReady()) {
            return versions;
        }
        try {
            QueryResp resp = client.query(QueryReq.builder()
                    .collectionName(props.getCollectionName())
                    .filter(field + " == \"" + value + "\"")
                    .outputFields(List.of(FIELD_ID, FIELD_CARD))
                    .limit(10_000)
                    .build());
            for (QueryResp.QueryResult result : resp.getQueryResults()) {
                Map<String, Object> entity = result.getEntity();
                Object id = entity.get(FIELD_ID);
                Object version = entity.get(FIELD_CARD);
                if (id != null) {
                    versions.put(((Number) id).longValue(),
                            version == null ? "" : String.valueOf(version));
                }
            }
        } catch (Exception e) {
            log.warn("表卡片版本查询失败 field={} value={} reason={}", field, value,
                    e.getClass().getSimpleName());
        }
        return versions;
    }

    @Override
    public List<Hit> search(long kbId, float[] vector, int topK) {
        List<Hit> hits = new ArrayList<>();
        if (!ensureReady()) {
            return hits;
        }
        try {
            SearchResp resp = client.search(SearchReq.builder()
                    .collectionName(props.getCollectionName())
                    .annsField(FIELD_VECTOR)
                    .metricType(IndexParam.MetricType.COSINE)
                    .data(List.of(new FloatVec(vector)))
                    .topK(Math.max(1, topK))
                    .filter(FIELD_KB + " == \"" + kbId + "\"")
                    .outputFields(List.of(FIELD_ID))
                    .build());
            if (resp.getSearchResults() == null) {
                return hits;
            }
            for (SearchResp.SearchResult result : resp.getSearchResults().stream()
                    .flatMap(List::stream).toList()) {
                Object id = result.getId();
                if (id != null) {
                    hits.add(new Hit(((Number) id).longValue(), result.getScore()));
                }
            }
        } catch (Exception e) {
            log.warn("表卡片检索失败 kbId={} reason={}", kbId, e.getClass().getSimpleName());
        }
        return hits;
    }
}