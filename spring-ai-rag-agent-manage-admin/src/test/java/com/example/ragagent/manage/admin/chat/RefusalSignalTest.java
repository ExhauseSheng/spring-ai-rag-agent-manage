package com.example.ragagent.manage.admin.chat;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** S42：生成层拒答信号必须 trim 后全等，不能用 contains（防正常答案误判）。 */
class RefusalSignalTest {

    @Test
    void matchesOnlyExactTokenAfterTrim() {
        assertThat(RefusalSignal.isToken(RefusalSignal.TOKEN)).isTrue();
        assertThat(RefusalSignal.isToken("  " + RefusalSignal.TOKEN + "\n")).isTrue();
        assertThat(RefusalSignal.isToken(null)).isFalse();
        assertThat(RefusalSignal.isToken("")).isFalse();
        // 模型直接输出标准话术也算拒答（trim 全等）
        assertThat(RefusalSignal.isRefusal("  " + ChatService.REFUSAL_ANSWER + "\n")).isTrue();
        assertThat(RefusalSignal.isRefusal("资料不足。" + ChatService.REFUSAL_ANSWER)).isFalse();
    }

    @Test
    void normalAnswerMentioningTokenIsNotTreatedAsRefusal() {
        String answer = "资料中提到 " + RefusalSignal.TOKEN + " 这个标记，但正常回答应继续。";
        assertThat(RefusalSignal.isToken(answer)).isFalse();
        // 泄漏到正文的 token 被替换成标准话术，但整体答案不被判为拒答
        assertThat(RefusalSignal.sanitize(answer)).doesNotContain(RefusalSignal.TOKEN)
                .contains(ChatService.REFUSAL_ANSWER);
    }

    @Test
    void sanitizeLeavesNormalTextUntouched() {
        assertThat(RefusalSignal.sanitize("普通答案 [1]")).isEqualTo("普通答案 [1]");
        assertThat(RefusalSignal.sanitize(null)).isNull();
    }
}