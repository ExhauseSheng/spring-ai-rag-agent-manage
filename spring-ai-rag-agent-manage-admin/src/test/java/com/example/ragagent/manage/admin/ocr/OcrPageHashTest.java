package com.example.ragagent.manage.admin.ocr;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;

/** B3：页指纹必须是标准 SHA-256 小写 hex（续跑判等与 content_hash 列一致）。 */
class OcrPageHashTest {

    @Test
    void sha256MatchesKnownVector() {
        String hash = OcrPageHash.sha256Hex("abc".getBytes(StandardCharsets.UTF_8));
        assertThat(hash).isEqualTo(
                "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
        assertThat(hash).hasSize(64);
    }

    @Test
    void sameBytesProduceSameHashAndDifferentBytesDoNot() {
        byte[] a = {1, 2, 3, 4};
        byte[] b = {1, 2, 3, 4};
        byte[] c = {1, 2, 3, 5};
        assertThat(OcrPageHash.sha256Hex(a)).isEqualTo(OcrPageHash.sha256Hex(b));
        assertThat(OcrPageHash.sha256Hex(a)).isNotEqualTo(OcrPageHash.sha256Hex(c));
    }

    @Test
    void emptyInputStillGives64HexChars() {
        String hash = OcrPageHash.sha256Hex(new byte[0]);
        assertThat(hash).hasSize(64).matches("[0-9a-f]{64}");
    }
}