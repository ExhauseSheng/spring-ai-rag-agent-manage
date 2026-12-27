package com.example.ragagent.manage.admin.table;

import java.io.InputStream;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import com.example.ragagent.manage.admin.common.LogSafe;
import com.example.ragagent.manage.admin.storage.StorageService;

/**
 * 表格提取编排：选提取器 → 独立流读原件 → 异常吞成 FAILED/UNSUPPORTED。
 *
 * <p><b>绝不向调用方抛异常</b>：表格是旁路能力，失败只落 {@code table_extract_status}，
 * 文档状态机（SUCCESS）不受影响（§8.1）。日志只记 docId/扩展名/异常类型，不记文件名与内容。</p>
 */
@Service
public class TableExtractionService {

    private static final Logger log = LoggerFactory.getLogger(TableExtractionService.class);

    private final TableExtractorRegistry registry;
    private final StorageService storageService;
    private final TableProperties props;

    /**
     * 硬超时执行池（深审 P2-3）：单 worker + 有界队列，超时 {@code Future.get} 强返回。
     *
     * <p>残余风险：POI/Tika 单次调用可能不响应 interrupt，worker 仍可能短暂占住——
     * 因此是单线程且有界队列，队列满直接拒绝（{@code EXTRACT_QUEUE_FULL}），不无限堆积。</p>
     */
    private final java.util.concurrent.ExecutorService extractionPool;

    public TableExtractionService(TableExtractorRegistry registry, StorageService storageService,
                                  TableProperties props) {
        this.registry = registry;
        this.storageService = storageService;
        this.props = props;
        this.extractionPool = new java.util.concurrent.ThreadPoolExecutor(1, 1, 0L,
                java.util.concurrent.TimeUnit.MILLISECONDS,
                new java.util.concurrent.ArrayBlockingQueue<>(4),
                runnable -> {
                    Thread thread = new Thread(runnable, "table-extract-worker");
                    thread.setDaemon(true);
                    return thread;
                },
                new java.util.concurrent.ThreadPoolExecutor.AbortPolicy());
    }

    /**
     * 提取（独立流，不改变现有段落解析的流生命周期）。
     *
     * <p><b>硬超时</b>：执行体在独立单线程池里跑，{@code get(extract-timeout-ms)} 超时立即
     * cancel + {@code FAILED(EXTRACT_TIMEOUT)}——不再依赖 extractor 自己友好返回。</p>
     *
     * @param kbId       知识库 ID（落表）
     * @param docId      文档 ID
     * @param ext        小写扩展名
     * @param filename   原始文件名（只做类型判断，不入日志）
     * @param storedPath 存储对象路径
     */
    public TableExtractionResult extract(Long kbId, Long docId, String ext, String filename,
                                         String storedPath) {
        if (!props.isEnabled()) {
            return TableExtractionResult.none("");
        }
        var found = registry.find(ext);
        if (found.isEmpty()) {
            return TableExtractionResult.unsupported("");
        }
        TableExtractor extractor = found.get();
        long timeout = Math.max(1L, props.getExtractTimeoutMs());
        TableExtractContext ctx = new TableExtractContext(kbId, docId, ext, filename,
                props.getTimezone(), System.currentTimeMillis() + timeout);
        try (InputStream in = storageService.load(storedPath)) {
            java.util.concurrent.Future<TableExtractionResult> future;
            try {
                future = extractionPool.submit(() -> extractor.extract(in, ctx));
            } catch (java.util.concurrent.RejectedExecutionException e) {
                log.warn("event=table_extract docId={} ext={} rejected=true reason=EXTRACT_QUEUE_FULL",
                        docId, ext);
                return TableExtractionResult.failed(extractor.version(), "EXTRACT_QUEUE_FULL");
            }
            return future.get(timeout, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.TimeoutException e) {
            log.warn("event=table_extract docId={} ext={} timeout=true reason=EXTRACT_TIMEOUT",
                    docId, ext);
            return TableExtractionResult.failed(extractor.version(), "EXTRACT_TIMEOUT");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("event=table_extract docId={} ext={} interrupted=true reason=EXTRACT_INTERRUPTED",
                    docId, ext);
            return TableExtractionResult.failed(extractor.version(), "EXTRACT_INTERRUPTED");
        } catch (java.util.concurrent.ExecutionException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            if (ctx.expired()) {
                log.warn("event=table_extract docId={} ext={} timeout=true reason=TIMEOUT", docId, ext);
                return TableExtractionResult.failed(extractor.version(), "EXTRACT_TIMEOUT");
            }
            log.warn("event=table_extract docId={} ext={} reason={}", docId, ext,
                    LogSafe.reason(LogSafe.TABLE_EXTRACT_FAILED, cause));
            return TableExtractionResult.failed(extractor.version(), "EXTRACT_FAILED");
        } catch (Exception e) {
            log.warn("event=table_extract docId={} ext={} reason={}", docId, ext,
                    LogSafe.reason(LogSafe.TABLE_EXTRACT_FAILED, e));
            return TableExtractionResult.failed(extractor.version(), "EXTRACT_FAILED");
        }
    }

    /** 支持的扩展名（接入层用来提前判 UNSUPPORTED，避免白开流）。 */
    public boolean supports(String ext) {
        return registry.supports(ext);
    }

    /** 版本号（无匹配时的展示/落库兜底）。 */
    public String versionOf(String ext) {
        return registry.find(ext).map(TableExtractor::version).orElse("");
    }

    /** 告警摘要：只保留稳定 code 与计数，去重后截断到列宽。 */
    public static String summarizeWarnings(List<String> warnings, int maxChars) {
        if (warnings == null || warnings.isEmpty()) {
            return null;
        }
        java.util.LinkedHashMap<String, Integer> counts = new java.util.LinkedHashMap<>();
        for (String warning : warnings) {
            if (warning != null && !warning.isBlank()) {
                counts.merge(warning, 1, Integer::sum);
            }
        }
        StringBuilder text = new StringBuilder();
        counts.forEach((code, count) -> {
            if (text.length() > 0) {
                text.append(',');
            }
            text.append(code);
            if (count > 1) {
                text.append('x').append(count);
            }
        });
        return text.length() <= maxChars ? text.toString() : text.substring(0, maxChars);
    }
}