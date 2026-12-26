package com.example.ragagent.manage.admin.testutil;

import java.time.Duration;
import java.util.function.BooleanSupplier;

/**
 * 条件等待：条件成立即刻返回，最长等到超时。
 *
 * <p>替代固定 {@code Thread.sleep(800)}：慢机器不再假红（条件一成立就过），快机器不再白等
 * （无固定睡眠）。超时消息必须带上「在等什么」，否则失败时无法定位。</p>
 */
public final class Await {

    /** 轮询间隔（30ms：足够细，又不至于把 CPU 打满）。 */
    private static final long POLL_MS = 30L;

    private Await() {
    }

    /**
     * 等到 {@code condition} 为真。
     *
     * @param what     等待目标的人类可读描述（进超时消息）
     * @param timeout  最长等待时长
     * @param condition 判定条件
     * @throws AssertionError 超时或被中断（中断标志已恢复）
     */
    public static void until(String what, Duration timeout, BooleanSupplier condition) {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (true) {
            if (condition.getAsBoolean()) {
                return;
            }
            if (System.nanoTime() >= deadline) {
                throw new AssertionError("等待超时 " + timeout.toMillis() + "ms：" + what);
            }
            try {
                Thread.sleep(POLL_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError("等待被中断：" + what, e);
            }
        }
    }
}