package com.example.ragagent.manage.admin.common;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/**
 * 只记稳定原因码：**任何形态的用户原文都不可能出现**（因为根本不读 {@code t.getMessage()}）。
 *
 * <p>四种形态都试：明文、URL 编码、JSON 转义、超长 300 字；同时断言码+类名、≤200、单行。</p>
 */
class LogSafeTest {

    private static final String SECRET = "机密子查询片段XYZ";

    private static String urlEncoded(String text) {
        StringBuilder sb = new StringBuilder();
        for (byte b : text.getBytes(java.nio.charset.StandardCharsets.UTF_8)) {
            sb.append('%').append(String.format("%02X", b));
        }
        return sb.toString();
    }

    private static void assertNoLeak(String reason, String... needles) {
        for (String needle : needles) {
            assertThat(reason).as("日志原因不得包含：" + needle).doesNotContain(needle);
        }
        assertThat(reason).contains(LogSafe.SUB_QUERY_FAILED).contains("IllegalStateException");
        assertThat(reason).doesNotContain("\n").doesNotContain("\r");
        assertThat(reason.length()).isLessThanOrEqualTo(LogSafe.MAX_REASON_CHARS);
    }

    @Test
    void plainSecretInMessageNeverAppears() {
        RuntimeException e = new IllegalStateException("search failed for query=" + SECRET);
        assertNoLeak(LogSafe.reason(LogSafe.SUB_QUERY_FAILED, e), SECRET);
    }

    @Test
    void urlEncodedSecretInMessageNeverAppears() {
        String encoded = urlEncoded(SECRET);
        RuntimeException e = new IllegalStateException("search failed for query=" + encoded);
        assertNoLeak(LogSafe.reason(LogSafe.SUB_QUERY_FAILED, e), SECRET, encoded);
    }

    @Test
    void jsonEscapedSecretInMessageNeverAppears() {
        String escaped = SECRET.replace("机", "\\u673a");
        RuntimeException e = new IllegalStateException("{\"query\":\"" + escaped + "\"}");
        assertNoLeak(LogSafe.reason(LogSafe.SUB_QUERY_FAILED, e), SECRET, "\\u673a");
    }

    @Test
    void longMessageIsStillNotRecordedAtAll() {
        RuntimeException e = new IllegalStateException(SECRET + "x".repeat(300) + "\nFAKE 2026-01-01 ERROR");
        String reason = LogSafe.reason(LogSafe.SUB_QUERY_FAILED, e);
        assertNoLeak(reason, SECRET, "FAKE 2026-01-01 ERROR", "x".repeat(10));
        assertThat(reason).isEqualTo("sub_query_failed:IllegalStateException");
    }

    @Test
    void nullThrowableYieldsCodePlusNull() {
        assertThat(LogSafe.reason(LogSafe.TRACE_WRITE_FAILED, null))
                .isEqualTo("trace_write_failed:null");
        assertThat(LogSafe.reason(null, null)).isEqualTo("unknown:null");
    }
}