package com.example.ragagent.manage.admin.table.tool;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.ThreadPoolExecutor;

import org.junit.jupiter.api.Test;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import com.example.ragagent.manage.admin.config.AsyncConfig;

/**
 * S1：两个工具专用 executor 必须有界（大小/队列/AbortPolicy/线程名），
 * 防止回到 commonPool 或无界排队。
 */
class ToolExecutorConfigTest {

    @Test
    void searchKbExecutorIsBounded() {
        ThreadPoolTaskExecutor executor = new AsyncConfig().searchKbExecutor();
        try {
            assertThat(executor.getCorePoolSize()).isEqualTo(2);
            assertThat(executor.getMaxPoolSize()).isEqualTo(2);
            assertThat(executor.getThreadPoolExecutor().getQueue().remainingCapacity())
                    .isEqualTo(8);
            assertThat(executor.getThreadPoolExecutor().getRejectedExecutionHandler())
                    .isInstanceOf(ThreadPoolExecutor.AbortPolicy.class);
            assertThat(executor.getThreadNamePrefix()).isEqualTo("tool-search-kb-");
        } finally {
            executor.shutdown();
        }
    }

    @Test
    void intentLlmExecutorIsBounded() {
        ThreadPoolTaskExecutor executor = new AsyncConfig().intentLlmExecutor();
        try {
            assertThat(executor.getCorePoolSize()).isEqualTo(1);
            assertThat(executor.getMaxPoolSize()).isEqualTo(1);
            assertThat(executor.getThreadPoolExecutor().getQueue().remainingCapacity())
                    .isEqualTo(4);
            assertThat(executor.getThreadPoolExecutor().getRejectedExecutionHandler())
                    .isInstanceOf(ThreadPoolExecutor.AbortPolicy.class);
            assertThat(executor.getThreadNamePrefix()).isEqualTo("tool-intent-llm-");
        } finally {
            executor.shutdown();
        }
    }

    /** S2：Stage1 规划阻塞调用必须有界（慢模型不累积孤儿任务）。 */
    @Test
    void toolStage1ExecutorIsBounded() {
        ThreadPoolTaskExecutor executor = new AsyncConfig().toolStage1Executor();
        try {
            assertThat(executor.getCorePoolSize()).isEqualTo(2);
            assertThat(executor.getMaxPoolSize()).isEqualTo(2);
            assertThat(executor.getThreadPoolExecutor().getQueue().remainingCapacity())
                    .isEqualTo(8);
            assertThat(executor.getThreadPoolExecutor().getRejectedExecutionHandler())
                    .isInstanceOf(ThreadPoolExecutor.AbortPolicy.class);
            assertThat(executor.getThreadNamePrefix()).isEqualTo("tool-stage1-");
        } finally {
            executor.shutdown();
        }
    }
}