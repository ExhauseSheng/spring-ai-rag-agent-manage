package com.example.ragagent.manage.admin.chunk;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.filter.Filter;
import org.springframework.ai.vectorstore.filter.FilterExpressionBuilder;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.example.ragagent.manage.admin.document.DocumentChunkMapper;
import com.example.ragagent.manage.admin.document.entity.DocumentChunk;
import com.example.ragagent.manage.admin.retrieval.MilvusV2IndexService;

/**
 * 分段向量化同步（排期 M3 #1；技术报告 §3.6）。
 *
 * <p>向量链路：Ollama {@code qwen3-embedding:0.6b}（1024 维）→ Milvus 单集合
 * {@code kb_chunks}，元数据带 kb_id/doc_id/chunk_seq（召回按 kb_id 过滤）。
 * 向量主键 = 分段 id（雪花串）——支持按分段/文档/知识库三级精准删除。</p>
 *
 * <p><b>失败隔离（技术报告 §3.4：解析失败与向量失败分开记）</b>：
 * 本服务所有公开方法内部吞异常只记日志，绝不向调用方抛出——
 * Ollama/Milvus 停机不阻断上传解析、分段编辑与删除；未成功写入的分段保持
 * {@code embedded=0}，由启动补刷（{@link #backfillMissing()}）在恢复后自愈。</p>
 *
 * <p><b>顺序设计</b>：先删同 id 旧向量再写入（Milvus 主键冲突防线），
 * 写成功才置 embedded=1；每批 16 段 + 1 次重试（技术报告 §6 V5 验证项）。</p>
 */
@Service
public class VectorSyncService {

    private static final Logger log = LoggerFactory.getLogger(VectorSyncService.class);

    /** 批量 embed 批大小（V5：Ollama 批量稳定性实测口径 16/批 + 重试）。 */
    private static final int EMBED_BATCH_SIZE = 16;
    /** 每批失败后的额外重试次数。 */
    private static final int EMBED_RETRY_TIMES = 1;

    private final VectorStore vectorStore;
    private final DocumentChunkMapper chunkMapper;
    private final JdbcTemplate jdbc;
    private final MilvusV2IndexService v2Index;

    public VectorSyncService(VectorStore vectorStore, DocumentChunkMapper chunkMapper, JdbcTemplate jdbc,
                             MilvusV2IndexService v2Index) {
        this.vectorStore = vectorStore;
        this.chunkMapper = chunkMapper;
        this.jdbc = jdbc;
        this.v2Index = v2Index;
    }

    // ===== 解析成功后整文档向量化（ParseTaskService 调用） =====

    /**
     * 解析成功提交后向量化该文档全部分段。
     *
     * @param purgeStaleFirst 是否先按 doc_id 清掉旧向量——重新解析时旧分段 id 与
     *                        新分段 id 不同，必须先清否则旧向量成"幽灵"（DB 联查
     *                        兜底虽能过滤展示，但会挤占 TopN 名额）
     */
    public void syncAfterParse(Long kbId, Long docId) {
        // 已在解析事务提交后调用（无事务 → 立即执行）；若未来被放进事务内，
        // 统一调度到提交后，避免"DB 回滚但向量已写"的外部状态分歧
        afterCommit(() -> doSyncAfterParse(kbId, docId));
    }

    private void doSyncAfterParse(Long kbId, Long docId) {
        try {
            List<DocumentChunk> chunks = chunkMapper.selectList(
                    new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<DocumentChunk>()
                            .eq(DocumentChunk::getDocId, docId)
                            .orderByAsc(DocumentChunk::getSeq));
            if (chunks.isEmpty()) {
                // 0 分段（如空 txt/扫描件）：只需清掉重解析前的旧向量
                removeDoc(docId);
                return;
            }
            int failures = embedBatches(kbId, docId, chunks, true);
            log.info("分段向量化完成 docId={} chunks={} failedBatches={}（失败批次 embedded=0，启动补刷重试）",
                    docId, chunks.size(), failures);
        } catch (Exception e) {
            // 顶层兜底：向量失败绝不影响解析状态（文档已落 SUCCESS，分开记账）
            log.error("分段向量化异常 docId={} reason={}（文档状态不受影响，启动补刷重试）",
                    docId, e.getMessage());
        }
    }

    // ===== 人工增删改联动（ChunkService / DocumentService / KnowledgeBaseService 调用） =====

    /** 编辑/新增单分段：先删同 id 旧向量再写入（内容保存即生效于召回）。 */
    public void upsertChunk(Long kbId, Long docId, Long chunkId) {
        // 与其他写方法一致：事务内调用时延迟到提交后执行（ChunkService.update/create 均 @Transactional）
        afterCommit(() -> doUpsertChunk(kbId, docId, chunkId));
    }

    private void doUpsertChunk(Long kbId, Long docId, Long chunkId) {
        DocumentChunk chunk = null;
        try {
            chunk = chunkMapper.selectById(chunkId);
            if (chunk == null) {
                removeChunk(chunkId);
                return;
            }
            vectorStore.delete(List.of(String.valueOf(chunkId)));
            vectorStore.add(List.of(toDocument(kbId, docId, chunk)));
            jdbc.update("UPDATE document_chunk SET embedded = 1 WHERE id = ?", chunkId);
        } catch (Exception e) {
            log.warn("分段向量更新失败 chunkId={} reason={}（内容已入库，置 embedded=0 待补刷）",
                    chunkId, e.getMessage());
            try {
                // 关键：写入失败时置 0，让补刷重写——否则旧向量滞留会造成"排序按旧文、展示按新文"错位
                jdbc.update("UPDATE document_chunk SET embedded = 0 WHERE id = ?", chunkId);
            } catch (Exception ignored) {
                // 标记失败仅导致补刷提前触发，不影响正确性（补刷按 id 重写幂等）
            }
        }
        // v2 双写（G1：单段编辑同步 hybrid 集合；v2 未就绪/失败仅记日志）
        if (chunk != null) {
            v2Index.tryInsertBatch(kbId, docId, List.of(Map.of(
                    "id", chunk.getId(), "doc_id", docId, "seq", chunk.getSeq(),
                    "content", chunk.getContent(), "kb_id", kbId)));
        }
    }

    /** 删除单分段：同步删向量（失败仅记日志，召回侧以 DB 联查兜底过滤）。 */
    public void removeChunk(Long chunkId) {
        afterCommit(() -> doRemoveChunk(chunkId));
    }

    private void doRemoveChunk(Long chunkId) {
        try {
            vectorStore.delete(List.of(String.valueOf(chunkId)));
        } catch (Exception e) {
            log.error("删除分段向量失败 chunkId={}（残留向量由召回 DB 联查兜底过滤）reason={}",
                    chunkId, e.getMessage());
        }
        // Int64 主键必须用 ids 删除（F5）：filter 形式 `id == "123"` 类型不匹配会静默失败
        v2Index.tryDeleteByIds(List.of(chunkId));
    }

    /** 删除文档：按 doc_id 过滤删除其全部向量。 */
    public void removeDoc(Long docId) {
        afterCommit(() -> doRemoveDoc(docId));
    }

    private void doRemoveDoc(Long docId) {
        try {
            vectorStore.delete(eq("doc_id", String.valueOf(docId)));
        } catch (Exception e) {
            log.error("删除文档向量失败 docId={}（残留向量由召回 DB 联查兜底过滤）reason={}",
                    docId, e.getMessage());
        }
        v2Index.tryDeleteByFilter("doc_id", String.valueOf(docId));
    }

    /** 删除知识库：按 kb_id 过滤删除其全部向量（KnowledgeBaseService 级联调用）。 */
    public void removeKb(Long kbId) {
        afterCommit(() -> doRemoveKb(kbId));
    }

    private void doRemoveKb(Long kbId) {
        try {
            vectorStore.delete(eq("kb_id", String.valueOf(kbId)));
        } catch (Exception e) {
            log.error("删除知识库向量失败 kbId={}（残留向量由召回 DB 联查兜底过滤）reason={}",
                    kbId, e.getMessage());
        }
        v2Index.tryDeleteByFilter("kb_id", String.valueOf(kbId));
    }

    // ===== 启动补刷（排期 M3 验收：M2 存量文档自动补刷向量） =====

    /**
     * 启动后异步补刷：所有 {@code embedded=0} 且所属文档为 SUCCESS 的分段。
     * 覆盖两类数据：① M2 存量分段（M3 上线前从未向量化）；② Ollama 停机期间
     * 写入失败的分段（恢复后重启即自愈，无需人工重解析）。
     */
    @Async("parseExecutor")
    @EventListener(ApplicationReadyEvent.class)
    public void backfillMissing() {
        try {
            List<Map<String, Object>> rows = jdbc.queryForList(
                    "SELECT c.id, c.doc_id, c.seq, c.content, d.kb_id "
                            + "FROM document_chunk c JOIN document d ON d.id = c.doc_id "
                            + "WHERE c.embedded = 0 AND d.status = 'SUCCESS'");
            if (rows.isEmpty()) {
                log.info("存量分段向量补刷：无待补刷数据");
                return;
            }
            // 按文档分组（同文档一次 purge=false 批量写，避免整库重嵌）
            Map<Long, List<DocumentChunk>> byDoc = new LinkedHashMap<>();
            Map<Long, Long> kbOfDoc = new LinkedHashMap<>();
            for (Map<String, Object> r : rows) {
                DocumentChunk c = new DocumentChunk();
                c.setId(((Number) r.get("id")).longValue());
                c.setDocId(((Number) r.get("doc_id")).longValue());
                c.setSeq(((Number) r.get("seq")).intValue());
                c.setContent((String) r.get("content"));
                byDoc.computeIfAbsent(c.getDocId(), k -> new ArrayList<>()).add(c);
                kbOfDoc.put(c.getDocId(), ((Number) r.get("kb_id")).longValue());
            }
            int totalChunks = 0;
            int totalFailures = 0;
            for (Map.Entry<Long, List<DocumentChunk>> e : byDoc.entrySet()) {
                totalChunks += e.getValue().size();
                totalFailures += embedBatches(kbOfDoc.get(e.getKey()), e.getKey(), e.getValue(), false);
            }
            log.info("存量分段向量补刷完成 docs={} chunks={} failedBatches={}",
                    byDoc.size(), totalChunks, totalFailures);
        } catch (Exception e) {
            log.error("存量分段向量补刷失败（下次启动重试）reason={}", e.getMessage());
        }
    }

    // ===== 内部实现 =====

    /**
     * 分批向量化（16/批 + 每批 1 次重试）。
     *
     * @param purgeStaleFirst 先按 doc_id 清旧向量（解析重写场景）
     * @return 失败批次数（>0 时批次内分段保持 embedded=0，补刷可重试）
     */
    private int embedBatches(Long kbId, Long docId, List<DocumentChunk> chunks, boolean purgeStaleFirst) {
        if (purgeStaleFirst) {
            try {
                vectorStore.delete(eq("doc_id", String.valueOf(docId)));
            } catch (Exception e) {
                // 清旧失败不阻断：残留旧 id 向量由召回 DB 联查兜底过滤
                log.warn("清理文档旧向量失败 docId={} reason={}", docId, e.getMessage());
            }
        }
        int failures = 0;
        for (int from = 0; from < chunks.size(); from += EMBED_BATCH_SIZE) {
            List<DocumentChunk> batch = chunks.subList(from, Math.min(from + EMBED_BATCH_SIZE, chunks.size()));
            if (!embedOneBatchWithRetry(kbId, docId, batch)) {
                failures++;
            }
        }
        return failures;
    }

    private boolean embedOneBatchWithRetry(Long kbId, Long docId, List<DocumentChunk> batch) {
        List<String> ids = batch.stream().map(c -> String.valueOf(c.getId())).toList();
        for (int attempt = 0; attempt <= EMBED_RETRY_TIMES; attempt++) {
            try {
                // 先删同 id 旧向量：Milvus 主键唯一，直接 insert 同 id 会整批失败
                vectorStore.delete(ids);
                vectorStore.add(batch.stream().map(c -> toDocument(kbId, docId, c)).toList());
                jdbc.batchUpdate("UPDATE document_chunk SET embedded = 1 WHERE id = ?",
                        batch.stream().<Object[]>map(c -> new Object[] {c.getId()}).toList());
                // v2 双写（G1：hybrid 集合增量同步；v2 未就绪/失败仅记日志，不影响 v1 成功）
                v2Index.tryInsertBatch(kbId, docId,
                        batch.stream().map(c -> Map.<String, Object>of(
                                "id", c.getId(), "doc_id", c.getDocId(), "seq", c.getSeq(),
                                "content", c.getContent(), "kb_id", kbId)).toList());
                return true;
            } catch (Exception e) {
                if (attempt < EMBED_RETRY_TIMES) {
                    log.info("向量化批次重试 docId={} batchStart={} reason={}",
                            docId, batch.get(0).getId(), e.getMessage());
                } else {
                    log.warn("向量化批次失败 docId={} batchStart={} size={} reason={}",
                            docId, batch.get(0).getId(), batch.size(), e.getMessage());
                }
            }
        }
        return false;
    }

    private Document toDocument(Long kbId, Long docId, DocumentChunk chunk) {
        return Document.builder()
                .id(String.valueOf(chunk.getId()))
                .text(chunk.getContent())
                // 元数据全用字符串：Milvus JSON 过滤表达式对字符串字面量最稳妥（召回按 kb_id 过滤）
                .metadata("kb_id", String.valueOf(kbId))
                .metadata("doc_id", String.valueOf(docId))
                .metadata("chunk_seq", chunk.getSeq())
                .build();
    }

    private static Filter.Expression eq(String key, String value) {
        return new FilterExpressionBuilder().eq(key, value).build();
    }

    /**
     * 事务安全调度（安全审查修复）：Milvus 是外部存储，**无法随 DB 事务回滚**——
     * 若在 @Transactional 内直接删/写向量，DB 回滚后向量已变更，形成永久分歧
     * （删除场景最严重：chunks 因回滚仍存在但向量已删，且其 embedded=1 不会被
     * 启动补刷重试，只能人工重解析修复）。
     *
     * <p>因此统一登记到"事务提交成功后"执行（afterCommit 同步回调，仍在请求线程内，
     * 毫秒级延迟不影响"删除/编辑立即生效于召回"的验收语义——召回侧另有 DB 联查
     * 兜底：已删分段即便向量暂在也不会被展示）；无事务上下文（如解析任务提交后、
     * 启动补刷）则立即执行。</p>
     */
    private static void afterCommit(Runnable action) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    action.run();
                }
            });
        } else {
            action.run();
        }
    }

    /** 供召回层复用的过滤表达式构造（kb 维度检索）。 */
    public static Filter.Expression kbFilter(Long kbId) {
        return eq("kb_id", String.valueOf(kbId));
    }

    /** 供召回层复用的检索请求构造（query + 临时 TopN/阈值 + kb 过滤）。 */
    public static SearchRequest searchRequest(String query, int topN, double threshold, Long kbId) {
        return SearchRequest.builder()
                .query(query)
                .topK(topN)
                .similarityThreshold(threshold)
                .filterExpression(kbFilter(kbId))
                .build();
    }
}
