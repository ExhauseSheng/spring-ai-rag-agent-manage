package com.example.ragagent.manage.admin.retrieval;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import io.milvus.v2.client.MilvusClientV2;
import io.milvus.v2.common.DataType;
import io.milvus.v2.common.IndexParam;
import io.milvus.v2.service.collection.request.AddFieldReq;
import io.milvus.v2.service.collection.request.CreateCollectionReq;
import io.milvus.v2.service.collection.request.DropCollectionReq;
import io.milvus.v2.service.collection.request.HasCollectionReq;
import io.milvus.v2.service.collection.request.LoadCollectionReq;
import io.milvus.v2.service.utility.request.FlushReq;
import io.milvus.v2.service.vector.request.DeleteReq;
import io.milvus.v2.service.vector.request.InsertReq;

/**
 * v2 混合索引管理（P1.1 G1）：建集合 / 全量重建 / 双写同步。
 *
 * <p>schema（POC-1 实测验证）：id Int64 主键 + text VarChar（chinese analyzer）+
 * embedding FloatVector(1024) + sparse SPARSE_FLOAT_VECTOR（BM25 function 输出）+
 * kb_id/doc_id VarChar + chunk_seq Int64；索引 dense AUTOINDEX/COSINE、
 * sparse SPARSE_INVERTED_INDEX/BM25。</p>
 *
 * <p>所有写方法失败均吞异常记日志（与 v1 的失败隔离口径一致）——
 * v2 不可用不影响上传/解析/删除主链路。</p>
 */
@Service
public class MilvusV2IndexService {

    private static final Logger log = LoggerFactory.getLogger(MilvusV2IndexService.class);

    /** 文本字段上限（字节）：分段 ≤2000 中文字符，8192 留足余量。 */
    static final int TEXT_MAX_LENGTH = 8192;

    private static final int EMBED_BATCH_SIZE = 16;

    private final MilvusClientV2 client;
    private final EmbeddingModel embeddingModel;
    private final JdbcTemplate jdbc;
    private final RetrievalProperties props;

    /** v2 集合是否就绪（建好且已 load）；未就绪时双写静默跳过、hybrid 检索降级。 */
    private final AtomicBoolean ready = new AtomicBoolean(false);

    /** 最近一次重建进度（rebuild 接口查询用）。 */
    private final AtomicReference<RebuildStats> progress = new AtomicReference<>(new RebuildStats("IDLE", 0, 0, 0, 0, 0, null));

    public MilvusV2IndexService(MilvusClientV2 client, EmbeddingModel embeddingModel,
                                JdbcTemplate jdbc, RetrievalProperties props) {
        this.client = client;
        this.embeddingModel = embeddingModel;
        this.jdbc = jdbc;
        this.props = props;
    }

    /** 重建进度（IDLE/RUNNING/DONE/FAILED）。 */
    public record RebuildStats(String state, int expected, int inserted, int failedBatches,
                               long startedAtMs, long finishedAtMs, String error) {
    }

    /** v2 是否就绪（检索/双写前置判断）。 */
    public boolean isReady() {
        return ready.get();
    }

    /** 启动时若 v2 已存在则标记就绪（不自动创建——首次创建走 rebuild）。 */
    public void markReadyIfCollectionExists() {
        try {
            if (Boolean.TRUE.equals(client.hasCollection(HasCollectionReq.builder()
                    .collectionName(props.getCollectionName()).build()))) {
                client.loadCollection(LoadCollectionReq.builder()
                        .collectionName(props.getCollectionName()).build());
                ready.set(true);
                log.info("混合检索 v2 集合已存在并加载 collection={}", props.getCollectionName());
            }
        } catch (Exception e) {
            log.warn("v2 集合存在性检查失败（hybrid 将降级纯向量）reason={}", e.getMessage());
        }
    }

    /** 异步全量重建（幂等：drop → create → 全量回填；跑完自动置 ready）。 */
    @Async("parseExecutor")
    public void rebuildAsync() {
        rebuild();
    }

    /**
     * 同步全量重建（幂等）。返回统计。供接口直调或异步包装。
     */
    public RebuildStats rebuild() {
        long start = System.currentTimeMillis();
        progress.set(new RebuildStats("RUNNING", 0, 0, 0, start, 0, null));
        try {
            dropIfExists();
            createCollection();
            // 只回填解析成功文档的分段（与 v1 embedded 口径一致）：FAILED 文档的分段
            // 不参与召回，进 v2 只会占名额并虚增 expected；expected 即本 SQL 命中行数。
            List<Map<String, Object>> rows = jdbc.queryForList(
                    "SELECT c.id, c.doc_id, c.seq, c.content, d.kb_id "
                            + "FROM document_chunk c JOIN document d ON d.id = c.doc_id "
                            + "WHERE d.status = 'SUCCESS'");
            int inserted = 0;
            int failed = 0;
            for (int from = 0; from < rows.size(); from += EMBED_BATCH_SIZE) {
                List<Map<String, Object>> batch =
                        rows.subList(from, Math.min(from + EMBED_BATCH_SIZE, rows.size()));
                if (tryInsertBatchInternal(batch)) {
                    inserted += batch.size();
                } else {
                    failed++;
                }
            }
            client.flush(FlushReq.builder()
                    .collectionNames(List.of(props.getCollectionName())).build());
            ready.set(true);
            RebuildStats stats = new RebuildStats("DONE", rows.size(), inserted, failed,
                    start, System.currentTimeMillis(), null);
            progress.set(stats);
            log.info("v2 索引重建完成 expected={} inserted={} failedBatches={} elapsedMs={}",
                    rows.size(), inserted, failed, System.currentTimeMillis() - start);
            return stats;
        } catch (Exception e) {
            ready.set(false);
            RebuildStats stats = new RebuildStats("FAILED", 0, 0, 0, start,
                    System.currentTimeMillis(), e.getMessage());
            progress.set(stats);
            log.error("v2 索引重建失败（检索将保持/降级纯向量）reason={}", e.getMessage());
            return stats;
        }
    }

    public RebuildStats currentProgress() {
        return progress.get();
    }

    /** 是否正在重建（防并发重复触发）。 */
    public boolean isRunning() {
        return "RUNNING".equals(progress.get().state());
    }

    private void dropIfExists() {
        try {
            if (Boolean.TRUE.equals(client.hasCollection(HasCollectionReq.builder()
                    .collectionName(props.getCollectionName()).build()))) {
                client.dropCollection(DropCollectionReq.builder()
                        .collectionName(props.getCollectionName()).build());
                log.info("v2 旧集合已删除（幂等重建）collection={}", props.getCollectionName());
            }
        } catch (Exception e) {
            log.warn("v2 drop 失败（继续重建可能冲突）reason={}", e.getMessage());
        }
    }

    private void createCollection() {
        CreateCollectionReq.CollectionSchema schema = CreateCollectionReq.CollectionSchema.builder().build();
        schema.addField(AddFieldReq.builder().fieldName("id")
                .dataType(DataType.Int64).isPrimaryKey(Boolean.TRUE).build());
        schema.addField(AddFieldReq.builder().fieldName("kb_id")
                .dataType(DataType.VarChar).maxLength(64).build());
        schema.addField(AddFieldReq.builder().fieldName("doc_id")
                .dataType(DataType.VarChar).maxLength(64).build());
        schema.addField(AddFieldReq.builder().fieldName("chunk_seq")
                .dataType(DataType.Int64).build());
        // analyzer 必须配在 text 字段上（POC-1 同口径）；BM25 function 本身不接受 params
        schema.addField(AddFieldReq.builder().fieldName("text")
                .dataType(DataType.VarChar).maxLength(TEXT_MAX_LENGTH)
                .enableAnalyzer(Boolean.TRUE)
                .analyzerParams(Map.of("type", props.getAnalyzer()))
                .build());
        schema.addField(AddFieldReq.builder().fieldName("embedding")
                .dataType(DataType.FloatVector).dimension(1024).build());
        schema.addField(AddFieldReq.builder().fieldName(HybridRetrievalService.SPARSE_FIELD)
                .dataType(DataType.SparseFloatVector).build());
        schema.addFunction(CreateCollectionReq.Function.builder()
                .name("bm25")
                .functionType(io.milvus.common.clientenum.FunctionType.BM25)
                .inputFieldNames(List.of("text"))
                .outputFieldNames(List.of(HybridRetrievalService.SPARSE_FIELD))
                .build());

        List<IndexParam> indexes = List.of(
                IndexParam.builder().fieldName("embedding")
                        .indexType(IndexParam.IndexType.AUTOINDEX)
                        .metricType(IndexParam.MetricType.COSINE).build(),
                IndexParam.builder().fieldName(HybridRetrievalService.SPARSE_FIELD)
                        .indexType(IndexParam.IndexType.SPARSE_INVERTED_INDEX)
                        .metricType(IndexParam.MetricType.BM25).build());

        client.createCollection(CreateCollectionReq.builder()
                .collectionName(props.getCollectionName())
                .collectionSchema(schema)
                .indexParams(indexes)
                .build());
        client.loadCollection(LoadCollectionReq.builder()
                .collectionName(props.getCollectionName()).build());
        log.info("v2 集合已创建并加载 collection={}（dense+BM25，analyzer={}）",
                props.getCollectionName(), props.getAnalyzer());
    }

    // ===== 双写同步（VectorSyncService 并行调用；失败仅记日志） =====

    /** 批量写入（先删同 id 旧向量再 insert，与 v1 主键冲突防线一致）。 */
    public boolean tryInsertBatch(Long kbId, Long docId, List<Map<String, Object>> chunkRows) {
        if (!ready.get()) {
            return false;
        }
        try {
            List<Object> ids = new ArrayList<>(chunkRows.stream()
                    .map(r -> (Object) ((Number) r.get("id")).longValue()).toList());
            client.delete(DeleteReq.builder()
                    .collectionName(props.getCollectionName())
                    .ids(new ArrayList<>(ids)).build());
            return tryInsertBatchInternal(chunkRows);
        } catch (Exception e) {
            log.warn("v2 批量写入失败 kbId={} size={} reason={}（v1 已成功，v2 可由下次重建修复）",
                    kbId, chunkRows.size(), e.getMessage());
            return false;
        }
    }

    /** 按过滤删除（kb_id/doc_id 维度，v1 删除联动）。 */
    public void tryDeleteByFilter(String field, String value) {
        if (!ready.get()) {
            return;
        }
        try {
            client.delete(DeleteReq.builder()
                    .collectionName(props.getCollectionName())
                    .filter(field + " == \"" + value + "\"").build());
        } catch (Exception e) {
            log.warn("v2 按过滤删除失败 {}={} reason={}（召回 DB 联查兜底过滤残留）",
                    field, value, e.getMessage());
        }
    }

    private boolean tryInsertBatchInternal(List<Map<String, Object>> rows) {
        try {
            List<String> texts = rows.stream().map(r -> (String) r.get("content")).toList();
            List<float[]> vectors = embeddingModel.embed(texts);
            List<JsonObject> data = new ArrayList<>(rows.size());
            for (int i = 0; i < rows.size(); i++) {
                Map<String, Object> r = rows.get(i);
                JsonObject row = new JsonObject();
                row.addProperty("id", ((Number) r.get("id")).longValue());
                row.addProperty("kb_id", String.valueOf(r.get("kb_id")));
                row.addProperty("doc_id", String.valueOf(r.get("doc_id")));
                row.addProperty("chunk_seq", ((Number) r.get("seq")).longValue());
                row.addProperty("text", (String) r.get("content"));
                JsonArray vec = new JsonArray(vectors.get(i).length);
                for (float v : vectors.get(i)) {
                    vec.add(v);
                }
                row.add("embedding", vec);
                data.add(row);
            }
            client.insert(InsertReq.builder()
                    .collectionName(props.getCollectionName())
                    .data(data).build());
            return true;
        } catch (Exception e) {
            log.warn("v2 批量写入异常 size={} reason={}", rows.size(), e.getMessage());
            return false;
        }
    }
}