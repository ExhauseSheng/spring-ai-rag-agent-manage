package com.example.ragagent.manage.admin.testutil;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** {@link Await} 自身行为：条件成立即刻返回、超时报错带目标、中断可恢复。 */
class AwaitTest {

    @Test
    void returnsImmediatelyWhenConditionAlreadyTrue() {
        long begin = System.nanoTime();

        Await.until("永不出现的条件", Duration.ofSeconds(5), () -> true);

        long elapsedMs = (System.nanoTime() - begin) / 1_000_000L;
        assertThat(elapsedMs).as("条件已成立就该立刻返回，不许睡到超时").isLessThan(500L);
    }

    @Test
    @Timeout(10)
    void timeoutMessageCarriesWhatWeWaitedFor() {
        long begin = System.nanoTime();

        assertThatThrownBy(() -> Await.until("inFlight==1", Duration.ofMillis(90), () -> false))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("等待超时")
                .hasMessageContaining("inFlight==1");

        long elapsedMs = (System.nanoTime() - begin) / 1_000_000L;
        assertThat(elapsedMs).isGreaterThanOrEqualTo(90L);
    }

    @Test
    @Timeout(10)
    void interruptIsRestoredBeforeFailing() {
        Thread.currentThread().interrupt();

        assertThatThrownBy(() -> Await.until("被打断", Duration.ofSeconds(1), () -> false))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("等待被中断");

        assertThat(Thread.interrupted()).as("中断标志必须被恢复").isTrue();
    }
}