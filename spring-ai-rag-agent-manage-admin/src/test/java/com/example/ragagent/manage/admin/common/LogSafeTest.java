package com.example.ragagent.manage.admin.common;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/**
 * CWE-117/532：日志原因必须**真的删掉** secret、中和换行控制字符、去敏 URL/参数、并截断。
 */
class LogSafeTest {

    private static final String SECRET = "机密子查询片段XYZ";

    @Test
    void secretIsReplacedNotJustTruncated() {
        RuntimeException e = new IllegalStateException("search failed for query=" + SECRET + " after 3s");

        String reason = LogSafe.reason(e, SECRET);

        assertThat(reason).doesNotContain(SECRET).contains("[query]");
        assertThat(reason).contains("IllegalStateException");
    }

    @Test
    void lineBreaksAndControlCharsAreNeutralized() {
        RuntimeException e = new IllegalStateException("boom\nFAKE 2026-01-01 ERROR injected\rnext\u0007bell");

        String reason = LogSafe.reason(e);

        assertThat(reason).doesNotContain("\n").doesNotContain("\r").doesNotContain("\u0007");
        assertThat(reason).contains("boom").contains("FAKE 2026-01-01 ERROR injected");
    }

    @Test
    void longMessageIsTruncatedToLimit() {
        RuntimeException e = new IllegalStateException("x".repeat(500));

        String reason = LogSafe.reason(e);

        assertThat(reason.length()).isLessThanOrEqualTo(LogSafe.MAX_REASON_CHARS);
    }

    @Test
    void urlUserinfoAndSensitiveParamsAreRedacted() {
        RuntimeException e = new IllegalStateException(
                "connect https://user:pa55@milvus.internal:19530/x?token=abc123&key=k9 failed");

        String reason = LogSafe.reason(e);

        assertThat(reason).doesNotContain("pa55").doesNotContain("abc123").doesNotContain("k9");
        assertThat(reason).contains("[redacted]");
    }

    @Test
    void nullThrowableYieldsEmptyReason() {
        assertThat(LogSafe.reason(null, "x")).isEmpty();
    }
}