package com.example.ragagent.manage.admin.chat;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.session.SessionEvent;
import org.springframework.ai.session.compaction.CompactionRequest;
import org.springframework.ai.session.compaction.CompositeCompactionTrigger;
import org.springframework.ai.session.compaction.TokenCountTrigger;
import org.springframework.ai.session.compaction.TurnCountTrigger;

/**
 * 上下文压缩边界单测（排期 M4 工程验收项："压缩边界（6 条/8K）有单测"）。
 *
 * <p>口径（已拍板决策 3 / ChatClientProvider 常量）：
 * 3 轮 ≈ 6 条原文为窗口；≥3 轮或 ≈5500 token（中文 ≈8K 字符）触发压缩。
 * 用真实 Trigger 对象 + 构造 CompactionRequest 断言触发边界。</p>
 */
class CompactionBoundaryTest {

    private static CompactionRequest request(int turns, List<SessionEvent> events) {
        // session 字段触发器不使用，传 null 即可
        return new CompactionRequest(null, events, turns);
    }

    private static SessionEvent msgEvent(String text) {
        // M4-001：Builder 强制要求 id/sessionId/timestamp 非空（starter 断言）
        return SessionEvent.builder()
                .id(java.util.UUID.randomUUID().toString())
                .sessionId("test-session")
                .timestamp(java.time.Instant.now())
                .type(org.springframework.ai.session.EventType.MESSAGE)
                .message(new UserMessage(text))
                .build();
    }

    @Test
    void turnTriggerFiresOnlyAfterWindowTurns() {
        TurnCountTrigger trigger = new TurnCountTrigger(3); // 3 轮 ≈ 6 条原文
        assertThat(trigger.shouldCompact(request(1, List.of()))).isFalse();
        assertThat(trigger.shouldCompact(request(3, List.of()))).isFalse(); // 恰 3 轮不压
        assertThat(trigger.shouldCompact(request(4, List.of()))).isTrue();  // 超出窗口才压
    }

    @Test
    void tokenTriggerFiresAround8kChars() {
        TokenCountTrigger trigger = TokenCountTrigger.builder().threshold(5500).build(); // ≈8K 中文字符
        // 短对话不触发
        assertThat(trigger.shouldCompact(request(1, List.of(msgEvent("你好，请问报销流程？"), msgEvent("报销需三步。")))))
                .isFalse();
        // 超长对话触发（8000 中文字符 ≈ 6000+ token > 5500）
        assertThat(trigger.shouldCompact(request(1, List.of(msgEvent("字".repeat(8000))))))
                .isTrue();
    }

    @Test
    void compositeTriggerFiresWhenAnyOfThemDoes() {
        CompositeCompactionTrigger composite = CompositeCompactionTrigger.anyOf(
                new TurnCountTrigger(3),
                TokenCountTrigger.builder().threshold(5500).build());
        // 轮数够、token 不够 → 任一成立即触发
        assertThat(composite.shouldCompact(request(5, List.of(msgEvent("短对话"))))).isTrue();
        // 轮数不够、token 超限 → 同样触发
        assertThat(composite.shouldCompact(request(1, List.of(msgEvent("字".repeat(8000)))))).isTrue();
        // 都不够 → 不触发
        assertThat(composite.shouldCompact(request(1, List.of(msgEvent("短对话"))))).isFalse();
    }
}