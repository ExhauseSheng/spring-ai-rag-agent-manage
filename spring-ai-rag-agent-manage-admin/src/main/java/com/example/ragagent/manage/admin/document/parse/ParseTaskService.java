package com.example.ragagent.manage.admin.document.parse;

import java.io.InputStream;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import com.example.ragagent.manage.admin.chunk.ParsedDocument;
import com.example.ragagent.manage.admin.chunk.SplitChunk;
import com.example.ragagent.manage.admin.chunk.SplitParams;
import com.example.ragagent.manage.admin.chunk.SplitStrategyFactory;
import com.example.ragagent.manage.admin.chunk.SplitStrategyType;
import com.example.ragagent.manage.admin.chunk.VectorSyncService;
import com.example.ragagent.manage.admin.document.DocumentChunkMapper;
import com.example.ragagent.manage.admin.document.DocumentMapper;
import com.example.ragagent.manage.admin.document.ParseStatus;
import com.example.ragagent.manage.admin.document.entity.DocumentChunk;
import com.example.ragagent.manage.admin.document.entity.KbDocument;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.example.ragagent.manage.admin.storage.StorageService;
import com.example.ragagent.manage.admin.table.TableIngestService;

/**
 * 异步解析任务（技术报告 §3.4：@Async 线程池 + MySQL 状态字段 + 前端轮询，无 MQ）。
 *
 * <p>管线：加载文档 → StorageService 读原件 → 结构化提取 → 策略切分 →
 * 事务内替换旧分段并落状态。失败隔离：单文档异常只影响自身状态，
 * 不影响同批其它文档（每文档独立提交一个异步任务）。</p>
 *
 * <p>状态机守卫（并发防线）：
 * <ul>
 *   <li>任务启动时文档必须仍为 PARSING，否则丢弃（可能已被删除/重复触发）</li>
 *   <li>成功/失败落库用 "WHERE status='PARSING'" 条件更新——
 *       若期间状态被并发改动（如二次重解析），本次结果不覆盖，避免状态回跳</li>
 * </ul></p>
 */
@Service
public class ParseTaskService {

    private static final Logger log = LoggerFactory.getLogger(ParseTaskService.class);

    /**
     * 分段写入全局锁（M2-004）：不同文档的解析写入事务串行化。
     *
     * <p>根因：并发解析时各事务对 document_chunk 的 DELETE（空表也加 gap 锁）与
     * 相邻雪花 doc_id 的 INSERT 在 REPEATABLE READ 下互相持有对方所需间隙锁，
     * 形成 MySQL 死锁（1213），合法文件随机解析失败。</p>
     *
     * <p>取舍：耗时的解析阶段（Tika/POI/PDFBox）仍并行，仅写库段（毫秒级）串行，
     * P0 单机 ≤10 文件规模下无吞吐影响，且比死锁重试更确定（零失败）。</p>
     */
    private final Object chunkWriteLock = new Object();

    private final DocumentMapper documentMapper;
    private final DocumentChunkMapper chunkMapper;
    private final StorageService storageService;
    private final DocumentStructureParser structureParser;
    private final SplitStrategyFactory strategyFactory;
    private final TransactionTemplate txTemplate;
    private final VectorSyncService vectorSyncService;
    private final TableIngestService tableIngestService;

    public ParseTaskService(DocumentMapper documentMapper, DocumentChunkMapper chunkMapper,
                            StorageService storageService, DocumentStructureParser structureParser,
                            SplitStrategyFactory strategyFactory, TransactionTemplate txTemplate,
                            VectorSyncService vectorSyncService,
                            TableIngestService tableIngestService) {
        this.documentMapper = documentMapper;
        this.chunkMapper = chunkMapper;
        this.storageService = storageService;
        this.structureParser = structureParser;
        this.strategyFactory = strategyFactory;
        this.txTemplate = txTemplate;
        this.vectorSyncService = vectorSyncService;
        this.tableIngestService = tableIngestService;
    }

    /**
     * 提交解析任务（上传/重新解析后调用）。@Async 使调用立即返回，
     * 前端轮询 status 直到终态。
     */
    @Async("parseExecutor")
    public void submit(Long docId) {
        try {
            doParse(docId);
        } catch (Exception e) {
            // 顶层兜底：任何未捕获异常都必须落到 FAILED，否则文档会永远卡在"解析中"
            log.error("解析任务顶层异常 docId={}", docId, e);
            markFailed(docId, truncate(e.getMessage()));
        }
    }

    private void doParse(Long docId) {
        KbDocument doc = documentMapper.selectById(docId);
        if (doc == null || !ParseStatus.PARSING.name().equals(doc.getStatus())) {
            log.warn("解析任务丢弃（文档不存在或状态已变化）docId={}", docId);
            return;
        }
        long begin = System.currentTimeMillis();
        try {
            // ① 读原件 ② 结构化提取
            ParsedDocument parsed;
            boolean emptyTextFile = doc.getSizeBytes() != null && doc.getSizeBytes() == 0
                    && ("txt".equalsIgnoreCase(doc.getExt()) || "md".equalsIgnoreCase(doc.getExt()));
            if (emptyTextFile) {
                // M2-010：0 字节 txt/md 不进解析器——Tika 对空流抛
                // "InputStream must have > 0 bytes"（tika-core），会误落 FAILED；
                // 文本类空文件语义上是"合法空文档"→ 策略产 0 段 → SUCCESS →
                // 前端"未解析出有效内容"空态（与指引 2.4-8、设计 4.3 一致）。
                // 仅限 txt/md：0 字节 pdf/docx 等是损坏文件，仍走解析失败语义（更合理）
                parsed = new ParsedDocument("", List.of());
            } else {
                try (InputStream in = storageService.load(doc.getStoredPath())) {
                    parsed = structureParser.parse(doc.getExt(), in);
                }
            }
            indexInternal(docId, doc, parsed, null, null);
            // ⑤ B1 表格旁路：**文档已 SUCCESS 之后**才提交到独立 tableExecutor（§8.1/深审 P2-3）。
            // 开关关闭时 submit 立即返回（不读文件、不写表）；表格失败/队列满都不影响文档状态。
            try {
                tableIngestService.submit(doc);
            } catch (Exception tableError) {
                log.warn("表格旁路提交异常（不影响文档状态）docId={} reason={}",
                        docId, tableError.getClass().getSimpleName());
            }
            log.info("解析完成 docId={} strategy={} costMs={}",
                    docId, doc.getSplitStrategy(), System.currentTimeMillis() - begin);
        } catch (Exception e) {
            log.warn("解析失败 docId={} reason={}", docId, e.getMessage());
            markFailed(docId, truncate(e.getMessage()));
        }
    }

    /**
     * OCR 管线复用入口（S39）：把已合并的 {@link ParsedDocument} 走同一套切分/替换/向量化。
     *
     * <p>终态在同一个事务 UPDATE 里同时写 {@code status=SUCCESS} 与 {@code ocr_status=SUCCESS/PARTIAL}，
     * 杜绝“SUCCESS + RUNNING”被外部看到。异常向上抛，由 OCR 任务落 {@code INDEX_FAILED}。</p>
     */
    public void indexParsed(Long docId, ParsedDocument parsed, String ocrStatus,
                            String ocrFailReason) throws Exception {
        KbDocument doc = documentMapper.selectById(docId);
        if (doc == null) {
            throw new IllegalStateException("文档不存在 docId=" + docId);
        }
        indexInternal(docId, doc, parsed, ocrStatus, ocrFailReason);
    }

    private void indexInternal(Long docId, KbDocument doc, ParsedDocument parsed,
                               String ocrStatus, String ocrFailReason) {
        // ③ 策略切分（文档记住自己的策略与参数——重解析沿用，改库默认不影响）
        SplitStrategyType type = SplitStrategyType.from(doc.getSplitStrategy());
        SplitParams params = SplitParams.of(
                doc.getSplitTargetLength() == null ? 500 : doc.getSplitTargetLength(),
                doc.getSplitOverlap() == null ? 50 : doc.getSplitOverlap(),
                doc.getSplitHeadingLevel() == null ? 2 : doc.getSplitHeadingLevel());
        List<SplitChunk> chunks = strategyFactory.split(type, parsed, params);
        // ④ 事务内替换旧分段 + 状态落 SUCCESS（重新解析旧分段被完全替换，无残留）。
        // 用 TransactionTemplate 而非 @Transactional：同类自调用不走代理，注解会静默失效
        // 分段写入串行化，消除并发 INSERT/DELETE 的 gap-lock 死锁（M2-004）
        synchronized (chunkWriteLock) {
            txTemplate.executeWithoutResult(status ->
                    replaceChunksAndComplete(docId, parsed, chunks, ocrStatus, ocrFailReason));
        }
        // ⑤ (M3) 分段向量化：事务提交后写 Milvus——放在锁外（Ollama 网络耗时
        // 不占用分段写入串行锁）。失败仅记日志、分段保持 embedded=0，
        // 由启动补刷自愈；绝不回抛（否则顶层 catch 会把已 SUCCESS 的文档误置 FAILED）
        vectorSyncService.syncAfterParse(doc.getKbId(), docId);
        log.info("解析完成 docId={} strategy={} chunks={}", docId, type, chunks.size());
    }

    /**
     * 替换分段并置 SUCCESS（须在 txTemplate 事务内调用）。
     * "删旧 + 插新 + 改状态"原子——中途失败回滚后仍保持原状态与原分段（不出现半替换）。
     */
    private void replaceChunksAndComplete(Long docId, ParsedDocument parsed, List<SplitChunk> chunks,
                                          String ocrStatus, String ocrFailReason) {
        // 守卫：仅 PARSING 状态可完成（防重复任务并发覆盖）
        var wrapper = new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<KbDocument>()
                .eq(KbDocument::getId, docId)
                .eq(KbDocument::getStatus, ParseStatus.PARSING.name())
                .set(KbDocument::getStatus, ParseStatus.SUCCESS.name())
                .set(KbDocument::getFailReason, null);
        if (ocrStatus != null) {
            // S39：终态同一条 UPDATE 写 document.status 与 ocr_status，杜绝 SUCCESS+RUNNING
            wrapper.set(KbDocument::getOcrStatus, ocrStatus)
                    .set(KbDocument::getOcrFailReason, ocrFailReason);
        }
        int updated = documentMapper.update(null, wrapper);
        if (updated == 0) {
            log.warn("解析完成被丢弃（状态已非解析中）docId={}", docId);
            return;
        }
        // 全量替换：先删该文档全部旧分段（重解析无残留的实现点）
        chunkMapper.delete(new LambdaQueryWrapper<DocumentChunk>().eq(DocumentChunk::getDocId, docId));
        int seq = 1;
        for (SplitChunk c : chunks) {
            DocumentChunk row = new DocumentChunk();
            row.setDocId(docId);
            row.setSeq(seq++);
            row.setContent(c.content());
            row.setCharCount(c.content().length());
            row.setSourceRef(sourceRefOf(parsed, c));
            chunkMapper.insert(row);
        }
    }

    /** 按分段起始偏移回填来源位置（章节标题链 / 第N页 / null→显示 -）。 */
    private String sourceRefOf(ParsedDocument parsed, SplitChunk c) {
        ParsedDocument.Section section = parsed.locate(c.startOffset());
        return section == null ? null : section.sourceRef();
    }

    /** 条件更新置 FAILED（WHERE status='PARSING'，防覆盖非解析中状态）。 */
    private void markFailed(Long docId, String reason) {
        try {
            documentMapper.update(null,
                    new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<KbDocument>()
                            .eq(KbDocument::getId, docId)
                            .eq(KbDocument::getStatus, ParseStatus.PARSING.name())
                            .set(KbDocument::getStatus, ParseStatus.FAILED.name())
                            .set(KbDocument::getFailReason, reason));
        } catch (Exception e) {
            log.error("落失败状态异常 docId={}", docId, e);
        }
    }

    /** 失败原因截断到列宽（fail_reason VARCHAR(500)），空消息给通用文案。 */
    private static String truncate(String msg) {
        if (msg == null || msg.isBlank()) {
            return "解析失败";
        }
        String oneLine = msg.replaceAll("\\s+", " ").trim();
        return oneLine.length() <= 500 ? oneLine : oneLine.substring(0, 500);
    }
}
