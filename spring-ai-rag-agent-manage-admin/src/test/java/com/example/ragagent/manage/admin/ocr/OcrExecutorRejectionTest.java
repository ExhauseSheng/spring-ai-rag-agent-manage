package com.example.ragagent.manage.admin.ocr;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import com.example.ragagent.manage.admin.config.AsyncConfig;

/**
 * A4：真 executor（core=max=1、queue=32、AbortPolicy）打满 33 个任务后，
 * 第 34 个必须真抛 TaskRejectedException —— 上传层据此回滚行/对象并 429。
 */
class OcrExecutorRejectionTest {

    @Test
    void realExecutorRejectsAfterQueueFull() throws Exception {
        ThreadPoolTaskExecutor executor = new AsyncConfig().ocrExecutor();
        CountDownLatch blocker = new CountDownLatch(1);
        try {
            for (int i = 0; i < 33; i++) {
                executor.execute(() -> {
                    try {
                        blocker.await(10, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                });
            }
            assertThatThrownBy(() -> executor.execute(() -> { }))
                    .isInstanceOf(TaskRejectedException.class);
        } finally {
            blocker.countDown();
            executor.shutdown();
        }
    }
}