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
}
