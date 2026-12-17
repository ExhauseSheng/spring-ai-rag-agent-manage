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

    /** 未就绪时双写跳过的 WARN 只打一次（避免每个文档/批次刷日志）。 */
    private final AtomicBoolean notReadyWarned = new AtomicBoolean(false);

    /**
     * rebuild 执行权（P1.1-S11 RV-001）：在<b>提交异步任务之前</b>同步段 CAS 抢占，
     * 消除「POST 返回到异步线程置 RUNNING」窗口期内的并发 drop/create 互踩。
     */
    private final AtomicBoolean running = new AtomicBoolean(false);

    /** 本次 rebuild 抢占时刻（毫秒），配合 {@code app.retrieval.rebuild-timeout-ms} 判僵死。 */
    private volatile long runningSince;

    /** 最近一次重建进度（rebuild 接口查询用）。 */
    private final AtomicReference<RebuildStats> progress = new AtomicReference<>(new RebuildStats("IDLE", 0, 0, 0, 0, 0, null, false));

    public MilvusV2IndexService(MilvusClientV2 client, EmbeddingModel embeddingModel,
                                JdbcTemplate jdbc, RetrievalProperties props) {
        this.client = client;
        this.embeddingModel = embeddingModel;
        this.jdbc = jdbc;
        this.props = props;
    }

    /** 重建进度（IDLE/RUNNING/DONE/FAILED）+ v2 就绪状态（ready，只增字段）。 */
    public record RebuildStats(String state, int expected, int inserted, int failedBatches,
                               long startedAtMs, long finishedAtMs, String error, boolean ready) {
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

    /**
     * 异步全量重建（幂等：drop → create → 全量回填；跑完自动置 ready）。
     *
     * <p>执行权由 {@link #tryAcquireRebuild()} 在提交前抢占（RV-001）；本方法 finally 释放。
     * 独立线程池 {@code rebuildExecutor}（单线程 + 队列 1 + AbortPolicy），不再与解析任务共用
     * CallerRuns 池——否则队列满时重建会在 HTTP 线程上同步跑 20s。</p>
     */
    @Async("rebuildExecutor")
    public void rebuildAsync() {
        try {
            rebuild();
        } finally {
            releaseRebuild();
        }
    }

    /**
     * 同步抢占 rebuild 执行权（CAS）。必须由调用方在<b>提交异步任务之前</b>调用；
     * 抢到后由 {@link #rebuildAsync()} 的 finally 或提交失败时的 {@link #releaseRebuild()} 释放。
     *
     * <p>僵死判定（RV-001）：已有 RUNNING 且持续超过 {@code rebuild-timeout-ms}（默认 10min）
     * → 打 WARN 并允许重新抢占，避免异步任务未启动/进程重启后 409 永久挡死。
     */
    public synchronized boolean tryAcquireRebuild() {
        long now = System.currentTimeMillis();
        if (running.compareAndSet(false, true)) {
            runningSince = now;
            return true;
        }
        long timeoutMs = props.getRebuildTimeoutMs();
        long since = runningSince;
        // synchronized：抢占/释放/判活互斥，避免读到「running=true 但 runningSince 尚未写入」的窗口
        // 而误判僵死、把刚抢到的新一轮 rebuild 释放掉
        if (since > 0 && now - since > timeoutMs) {
            // 僵死：先释放旧执行权，再 CAS 抢占（并发下可能被别人先抢到 → 返回 false）
            running.compareAndSet(true, false);
            if (running.compareAndSet(false, true)) {
                runningSince = now;
                log.warn("上一次 rebuild 疑似僵死（runningSince={}，超过 rebuild-timeout-ms={}ms），已允许重新抢占",
                        since, timeoutMs);
                return true;
            }
        }
        return false;
    }

    /** 释放 rebuild 执行权（幂等）。 */
    public synchronized void releaseRebuild() {
        running.set(false);
    }

    /**
     * 同步全量重建（幂等）。返回统计。供接口直调或异步包装。
     */
    public RebuildStats rebuild() {
        long start = System.currentTimeMillis();
        // 重建期间集合被 drop/重建：先置未就绪，hybrid 检索即降级纯向量（不许读到半成品）
        ready.set(false);
        progress.set(new RebuildStats("RUNNING", 0, 0, 0, start, 0, null, false));
        try {
            dropIfExists();
            createCollection();
            // 只回填解析成功文档的分段（与 v1 embedded 口径一致）：FAILED 文档的分段
            // 不参与召回，进 v2 只会占名额并虚增 expected；expected 即本 SQL 命中行数。
            List<Map<String, Object>> rows = jdbc.queryForList(
                    "SELECT c.id, c.doc_id, c.seq, c.content, d.kb_id "
                            + "FROM document_chunk c JOIN document d ON d.id = c.doc_id "
                            + "WHERE d.status = 'SUCCESS'");
            // 先回填 expected（SQL 命中行数），status 在第一批 insert 前就能看到总量
            progress.set(new RebuildStats("RUNNING", rows.size(), 0, 0, start, 0, null, false));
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
                // 每批 insert 后实时更新进度（RV-001：status 能看到 inserted 递增而非只等最终态）
                progress.set(new RebuildStats("RUNNING", rows.size(), inserted, failed,
                        start, 0, null, false));
            }
            client.flush(FlushReq.builder()
                    .collectionNames(List.of(props.getCollectionName())).build());
            ready.set(true);
            RebuildStats stats = new RebuildStats("DONE", rows.size(), inserted, failed,
                    start, System.currentTimeMillis(), null, true);
            progress.set(stats);
            log.info("v2 索引重建完成 expected={} inserted={} failedBatches={} elapsedMs={}",
                    rows.size(), inserted, failed, System.currentTimeMillis() - start);
            return stats;
        } catch (Exception e) {
            ready.set(false);
            RebuildStats stats = new RebuildStats("FAILED", 0, 0, 0, start,
                    System.currentTimeMillis(), e.getMessage(), false);
            progress.set(stats);
            log.error("v2 索引重建失败（检索将保持/降级纯向量）reason={}", e.getMessage());
            return stats;
        }
    }

    public RebuildStats currentProgress() {
        return progress.get();
    }

    /**
     * 查询用状态：进度快照 + <b>实时</b> ready。
     *
     * <p>progress 里的 ready 是写入快照时的值；进程重启后启动检查会把 ready 置 true，
     * 但 progress 仍是 IDLE(false) 快照——status 必须读活的 ready，否则 RV-002 验收永远 false。</p>
     */
    public RebuildStats currentStatus() {
        RebuildStats p = progress.get();
        return new RebuildStats(p.state(), p.expected(), p.inserted(), p.failedBatches(),
                p.startedAtMs(), p.finishedAtMs(), p.error(), ready.get());
    }

    /**
     * 是否正在重建（防并发重复触发）。以执行权 CAS 为准，而非 progress.state——
     * 后者由异步线程进入 rebuild() 才置 RUNNING，存在提交窗口期（RV-001）。
     * 超过 {@code rebuild-timeout-ms} 视为僵死 → 返回 false（允许重新抢占）。
     */
    public synchronized boolean isRunning() {
        if (!running.get()) {
            return false;
        }
        long since = runningSince;
        // running=true 但 since 尚未写入（极小窗口）按“运行中”处理，不能误判僵死
        return since == 0 || System.currentTimeMillis() - since <= props.getRebuildTimeoutMs();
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
            // RV-002：重启后若启动检查没跑（或 v2 未建），双写会静默失效——首次明确告警一次
            if (notReadyWarned.compareAndSet(false, true)) {
                log.warn("v2 未就绪，双写跳过（collection={}）——后续跳过不再重复告警；执行 rebuild 后恢复",
                        props.getCollectionName());
            }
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

    /**
     * 按主键删除单/多分段（P1.1-S15 F5）。主键删除最稳，且不存在类型/引号问题。
     *
     * <p>删除单分段必须走本方法：{@code id} 是 Int64，用 {@link #tryDeleteByFilter}
     * 拼 {@code id == "123"} 会因字段类型与字符串字面量不匹配而删除失败，v2 残留旧向量。</p>
     */
    public void tryDeleteByIds(List<Long> chunkIds) {
        if (!ready.get() || chunkIds == null || chunkIds.isEmpty()) {
            return;
        }
        try {
            client.delete(DeleteReq.builder()
                    .collectionName(props.getCollectionName())
                    .ids(new ArrayList<Object>(chunkIds)).build());
        } catch (Exception e) {
            log.warn("v2 按主键删除失败 ids={} reason={}（召回 DB 联查兜底过滤残留）",
                    chunkIds, e.getMessage());
        }
    }

    /**
     * 按过滤删除（<b>只用于字符串字段</b>：{@code doc_id}/{@code kb_id}，VarChar）。
     *
     * <p>数值字段（{@code id}/{@code chunk_seq}，Int64）不要用本方法——拼出的
     * {@code id == "123"} 类型不匹配会删除失败；请用 {@link #tryDeleteByIds(List)}。</p>
     */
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