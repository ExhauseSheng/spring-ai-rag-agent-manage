package com.example.ragagent.manage.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.ActiveProfiles;

import com.example.ragagent.manage.admin.auth.captcha.CaptchaService;
import com.example.ragagent.manage.admin.auth.captcha.IssuedCaptcha;

@SpringBootTest
@ActiveProfiles("test")
class CaptchaServiceTest {

    @Autowired
    private CaptchaService captchaService;

    @Autowired
    private StringRedisTemplate redis;

    @BeforeEach
    void clearKeys() {
        Set<String> keys = redis.keys("auth:captcha:*");
        if (keys != null && !keys.isEmpty()) {
            redis.delete(keys);
        }
    }

    private static String key(String captchaId) {
        return "auth:captcha:" + captchaId;
    }

    private static String sha256Hex(String value) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        return HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
    }

    private static String wrongCode(String code) {
        return code.equals("AAAA") ? "BBBB" : "AAAA";
    }

    @Test
    void issueStoresHashWithTtl() throws Exception {
        IssuedCaptcha issued = captchaService.issue();
        String k = key(issued.captchaId());
        String stored = redis.opsForValue().get(k);
        assertThat(stored).isNotNull();
        assertThat(stored).isNotEqualTo(issued.code());
        assertThat(stored).matches("[0-9a-f]{64}");
        assertThat(stored).isEqualTo(sha256Hex(issued.captchaId() + ":" + issued.code()));
        Long ttl = redis.getExpire(k, TimeUnit.SECONDS);
        assertThat(ttl).isBetween(110L, 120L);
        assertThat(issued.ttl()).isEqualTo(java.time.Duration.ofSeconds(120));
    }

    @Test
    void verifyCorrectConsumesOnce() {
        IssuedCaptcha issued = captchaService.issue();
        assertThat(captchaService.verifyAndConsume(issued.captchaId(), issued.code())).isTrue();
        assertThat(redis.hasKey(key(issued.captchaId()))).isFalse();
        assertThat(captchaService.verifyAndConsume(issued.captchaId(), issued.code())).isFalse();
    }

    @Test
    void verifyWrongAlsoConsumes() {
        IssuedCaptcha issued = captchaService.issue();
        assertThat(captchaService.verifyAndConsume(issued.captchaId(), wrongCode(issued.code()))).isFalse();
        assertThat(redis.hasKey(key(issued.captchaId()))).isFalse();
    }

    @Test
    void verifyReplayFails() {
        IssuedCaptcha issued = captchaService.issue();
        assertThat(captchaService.verifyAndConsume(issued.captchaId(), issued.code())).isTrue();
        assertThat(captchaService.verifyAndConsume(issued.captchaId(), issued.code())).isFalse();
    }

    @Test
    void verifyExpiredFails() {
        IssuedCaptcha issued = captchaService.issue();
        redis.delete(key(issued.captchaId()));
        assertThat(captchaService.verifyAndConsume(issued.captchaId(), issued.code())).isFalse();
    }

    @Test
    void verifyMalformedIdFails() {
        for (String bad : new String[] {"../../x", "a".repeat(100), "not-a-uuid",
                "3f2a6c1e-9b7d-4c2a-8f10-5d6e7a8b9c0Z"}) {
            assertThat(captchaService.verifyAndConsume(bad, "AAAA")).isFalse();
        }
        assertThat(redis.keys("auth:captcha:*")).isEmpty();
    }

    @Test
    void codeIsCaseInsensitiveAndTrimmed() {
        IssuedCaptcha issued = captchaService.issue();
        String input = "  " + issued.code().toLowerCase(Locale.ROOT) + "  ";
        assertThat(captchaService.verifyAndConsume(issued.captchaId(), input)).isTrue();
    }

    @Test
    void imageIsPngDataUrl() {
        IssuedCaptcha issued = captchaService.issue();
        String prefix = "data:image/png;base64,";
        assertThat(issued.image()).startsWith(prefix);
        byte[] png = Base64.getDecoder().decode(issued.image().substring(prefix.length()));
        assertThat(png).startsWith((byte) 0x89, (byte) 0x50, (byte) 0x4E, (byte) 0x47,
                (byte) 0x0D, (byte) 0x0A, (byte) 0x1A, (byte) 0x0A);
    }

    @Test
    void pngDoesNotEmbedCode() {
        IssuedCaptcha issued = captchaService.issue();
        String prefix = "data:image/png;base64,";
        byte[] png = Base64.getDecoder().decode(issued.image().substring(prefix.length()));
        byte[] codeBytes = issued.code().getBytes(StandardCharsets.US_ASCII);
        assertThat(indexOf(png, codeBytes)).isEqualTo(-1);
    }

    private static int indexOf(byte[] haystack, byte[] needle) {
        outer:
        for (int i = 0; i <= haystack.length - needle.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (haystack[i + j] != needle[j]) {
                    continue outer;
                }
            }
            return i;
        }
        return -1;
    }

    @Test
    void codeLengthMatchesConfig() {
        IssuedCaptcha issued = captchaService.issue();
        assertThat(issued.code()).hasSize(4).matches("[0-9A-Z]{4}");
        assertThat(issued.captchaId()).matches("^[0-9a-f-]{36}$");
    }
}
