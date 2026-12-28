package com.example.ragagent.manage.admin.config;

import java.util.concurrent.ThreadPoolExecutor;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

/**
 * 解析任务线程池（技术报告 §3.4：@Async 线程池，无 MQ——单机低并发不过度设计）。
 *
 * <p>容量语义：单次最多 10 个文件、上传频率低——核心 2 线程足够；
 * 队列 100 吸收突发批量；拒绝策略 CallerRuns 背压（队列满时提交线程自己执行，
 * 保证任务不丢，上传接口只是变慢而非报错）。</p>
 */
@Configuration
@EnableAsync
public class AsyncConfig {

    @Bean("parseExecutor")
    public ThreadPoolTaskExecutor parseExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(2);
        executor.setMaxPoolSize(4);
        executor.setQueueCapacity(100);
        executor.setThreadNamePrefix("doc-parse-");
        // 队列满 → 提交线程执行（背压降速，任务零丢失）
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.CallerRunsPolicy());
        executor.initialize();
        return executor;
    }

    /**
     * v2 索引重建专用线程池（P1.1-S11 RV-001）：单线程 + 队列 1 + AbortPolicy。
     *
     * <p>不与 {@code parseExecutor} 共用：后者 CallerRunsPolicy 会在队列满时把重建压回
     * HTTP 线程同步执行（20s+ 请求超时）。这里队列满直接拒绝 → 接口返回 503「系统繁忙」，
     * 与 409「已在重建」区分。</p>
     */
    @Bean("rebuildExecutor")
    public ThreadPoolTaskExecutor rebuildExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(1);
        executor.setMaxPoolSize(1);
        executor.setQueueCapacity(1);
        executor.setThreadNamePrefix("index-rebuild-");
        // 队列满 → 拒绝（明确的「系统繁忙」，不占用调用线程）
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());
        executor.initialize();
        return executor;
    }

    /**
     * OCR 专用线程池（P1.2-S39）：单 worker + 队列 32 + AbortPolicy。
     *
     * <p>单 worker 天然保证 OCR 侧车串行/独占；队列满直接抛 {@code TaskRejectedException}，
     * 上传层据此回滚 document 行与已存对象并返回 429（绝不 CallerRuns 把 OCR 压回 HTTP 线程）。</p>
     */
    @Bean("ocrExecutor")
    public ThreadPoolTaskExecutor ocrExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(1);
        executor.setMaxPoolSize(1);
        executor.setQueueCapacity(32);
        executor.setThreadNamePrefix("ocr-");
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());
        executor.initialize();
        return executor;
    }

    /**
     * qa_trace 专用线程池（P1.1-S15  F1）：<b>单线程</b> + 队列 500 + AbortPolicy。
     *
     * <p>为什么要单线程：{@code record()} 的 insert 与问答收尾的 {@code attachUsage()} update
     * 必须<b>同队列 FIFO</b> 执行——原先共用 core=2 的 parseExecutor，update 可能在 insert
     * 之前跑到其它线程上 → 影响 0 行、usage_id 恒 NULL 且静默无日志。</p>
     *
     * <p>队列满直接拒绝（调用方 catch + WARN），不占用业务线程；trace 是尽力而为。</p>
     */
    @Bean("traceExecutor")
    public ThreadPoolTaskExecutor traceExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(1);
        executor.setMaxPoolSize(1);
        executor.setQueueCapacity(500);
        executor.setThreadNamePrefix("qa-trace-");
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());
        executor.initialize();
        return executor;
    }

    /**
     * 表格抽取专用线程池（B1 深审 P2-3）：单 worker + 队列 8 + AbortPolicy。
     *
     * <p>为什么不复用 {@code parseExecutor}：表抽取最长 60s，共用会把解析线程占住、批量上传时排队；
     * 队列满直接拒绝（调用侧只写 {@code table_extract_status=PARTIAL + TABLE_QUEUE_FULL}，
     * **绝不让文档 FAILED**，也不把任务压回 HTTP 线程）。</p>
     */
    @Bean("tableExecutor")
    public ThreadPoolTaskExecutor tableExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(1);
        executor.setMaxPoolSize(1);
        executor.setQueueCapacity(8);
        executor.setThreadNamePrefix("table-extract-");
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());
        executor.initialize();
        return executor;
    }

    /**
     * search_kb 专用（S1）：2 worker + 队列 8 + AbortPolicy。
     *
     * <p>不占 ForkJoinPool.commonPool：RecallService 的 HTTP/Milvus/DB 是阻塞调用，commonPool 线程被占后
     * 无法中断（cancel 不抛），慢召回会累积孤儿任务。队列满 → TaskRejectedException，
     * handler 映射为 {@code BUDGET_EXCEEDED}（资源已饱和，等同预算拒绝），不压回 HTTP 线程。</p>
     */
    @Bean("searchKbExecutor")
    public ThreadPoolTaskExecutor searchKbExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(2);
        executor.setMaxPoolSize(2);
        executor.setQueueCapacity(8);
        executor.setThreadNamePrefix("tool-search-kb-");
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());
        executor.initialize();
        return executor;
    }

    /**
     * 意图 LLM 分类器专用（S1）：单 worker + 队列 4 + AbortPolicy。
     *
     * <p>分类器只允许 1 次/问且 1.5s 超时；单 worker 保证串行，队列满 → 拒绝 → 门回退 RAG（UNCERTAIN）。</p>
     */
    @Bean("intentLlmExecutor")
    public ThreadPoolTaskExecutor intentLlmExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(1);
        executor.setMaxPoolSize(1);
        executor.setQueueCapacity(4);
        executor.setThreadNamePrefix("tool-intent-llm-");
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());
        executor.initialize();
        return executor;
    }

    /**
     * Stage1 规划专用（S2）：2 worker + 队列 8 + AbortPolicy。
     *
     * <p>Stage1 是阻塞 ChatModel 调用（HTTP），不能用 commonPool/cancel 不中断；有界队列保证慢模型
     * 不会累积孤儿任务。队列满 → 拒绝 → 回退原 RAG（不压 HTTP 线程）。</p>
     */
    @Bean("toolStage1Executor")
    public ThreadPoolTaskExecutor toolStage1Executor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(2);
        executor.setMaxPoolSize(2);
        executor.setQueueCapacity(8);
        executor.setThreadNamePrefix("tool-stage1-");
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());
        executor.initialize();
        return executor;
    }
}
