package com.example.ragagent.manage.admin.chat;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.Test;

import com.example.ragagent.manage.admin.recall.dto.RecallResult;

/**
 * B1-B 深审 P1-1：三开关默认关时，prompt 必须与 A 版本（{@code f47b985}）**逐字符相同**。
 *
 * <p>fixture 故意让 {@code contextText != content} 且带 {@code sourceRef}——只要实现偷偷把
 * 上下文或「位置：」标签拼进 prompt，这里的逐字符断言就会红。</p>
 */
class ChatServicePromptTest {

    private static RecallResult.Hit hit(int rank, String content, String contextText, String sourceRef) {
        return new RecallResult.Hit(rank, 0.9, 1L, "doc.pdf", rank, (long) rank, content,
                "vector", null, null, null, 0, rank - 1, sourceRef, contextText,
                contextText.length(), false, 10, 12);
    }

    @Test
    void contextOffPromptIsByteIdenticalToLegacyShape() {
        List<RecallResult.Hit> hits = List.of(
                hit(1, "中心段落一", "中心段落一\n邻居上文", "第 3 页"),
                hit(2, "中心段落二", "中心段落二\n邻居下文", "第 4 页"));

        String prompt = ChatService.buildSystemPrompt("SYS", hits, false);

        // A 版本（f47b985）的精确形态：无「位置：」标签、正文用 content
        String expected = "SYS\n\n以下是从知识库检索到的参考资料（已自动编号）：\n\n"
                + "[1] 来源：doc.pdf 分段#1\n中心段落一\n\n"
                + "[2] 来源：doc.pdf 分段#2\n中心段落二\n\n"
                + "仅依据以上资料回答，并在关键结论后使用 [编号] 标注引用出处；资料不足以回答时直接说明。"
                + com.example.ragagent.manage.admin.chat.RefusalSignal.INSTRUCTION;

        assertThat(prompt).isEqualTo(expected);
    }

    @Test
    void contextOnPromptUsesContextTextAndLocationLabel() {
        List<RecallResult.Hit> hits = List.of(
                hit(1, "中心段落一", "中心段落一\n邻居上文", "第 3 页"));

        String prompt = ChatService.buildSystemPrompt("SYS", hits, true);

        assertThat(prompt).contains(" 位置：第 3 页").contains("邻居上文");
        assertThat(prompt).doesNotContain("SYS\n\n以下是从知识库检索到的参考资料（已自动编号）：\n\n"
                + "[1] 来源：doc.pdf 分段#1\n中心段落一\n\n仅依据");
    }

    /**
     * 必修 1：走 {@code ChatService.systemPromptFor}（两个真实调用点都经它），覆盖
     * 「调用点是否把 recall.contextEnabled() 传下去」。把该处改成恒 true 必须让本用例红。
     */
    @Test
    void systemPromptForReadsContextFlagFromRecallResult() {
        List<RecallResult.Hit> hits = List.of(
                hit(1, "中心段落一", "中心段落一\n邻居上文", "第 3 页"));
        RecallResult off = new RecallResult(5, 0.5, hits, "q", null, 0, 0, false, "VECTOR",
                false, false, false, false, false, false, 0, null, null, false);
        RecallResult on = off.withContextEnabled(true);

        String promptOff = ChatService.systemPromptFor("SYS", off);
        assertThat(promptOff).doesNotContain("位置：");
        assertThat(promptOff).contains("[1] 来源：doc.pdf 分段#1\n中心段落一\n");
        assertThat(promptOff).doesNotContain("邻居上文");

        String promptOn = ChatService.systemPromptFor("SYS", on);
        assertThat(promptOn).contains(" 位置：第 3 页").contains("邻居上文");
    }
}
