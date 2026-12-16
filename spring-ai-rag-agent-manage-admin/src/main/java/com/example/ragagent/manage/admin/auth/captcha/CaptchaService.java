package com.example.ragagent.manage.admin.auth.captcha;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import com.wf.captcha.SpecCaptcha;
import com.wf.captcha.base.Captcha;

import jakarta.annotation.PostConstruct;

/**
 * 图形验证码生成、Redis 存储与一次性原子消费。
 *
 * <p>Redis key：{@code auth:captcha:{captchaId}}，value 为
 * {@code SHA-256(captchaId + ":" + 大写答案)} 的十六进制，TTL 默认 120s。</p>
 */
@Service
public class CaptchaService {

    private static final Logger log = LoggerFactory.getLogger(CaptchaService.class);
    private static final String KEY_PREFIX = "auth:captcha:";
    private static final Pattern CAPTCHA_ID_PATTERN = Pattern.compile("^[0-9a-f-]{36}$");
    private static final int WIDTH = 130;
    private static final int HEIGHT = 48;
    private static final String DATA_URL_PREFIX = "data:image/png;base64,";

    /**
     * Lua 原子 GET + DEL：并发提交同一 captchaId 时只有一个请求能拿到值；
     * 只要键存在，无论后续比较对错都已被删除（一次性消费，防「一次识别多次尝试」）。
     * 不使用 GETDEL，兼容 Redis 6.2 以下版本。
     */
    private static final DefaultRedisScript<String> CONSUME_SCRIPT = new DefaultRedisScript<>(
            "local v = redis.call('GET', KEYS[1])\n"
                    + "if v then redis.call('DEL', KEYS[1]) end\n"
                    + "return v",
            String.class);

    private final StringRedisTemplate redis;
    private final CaptchaProperties properties;

    public CaptchaService(StringRedisTemplate redis, CaptchaProperties properties) {
        this.redis = redis;
        this.properties = properties;
    }

    @PostConstruct
    void warnIfDisabled() {
        if (!properties.isEnabled()) {
            log.warn("图形验证码登录已关闭（app.auth.captcha.enabled=false）；仅限测试/应急回滚场景，生产应保持开启");
        }
    }

    /**
     * 生成验证码并写入 Redis。Redis 异常直接向上抛出，由调用方统一转 503（fail-closed）。
     */
    public IssuedCaptcha issue() {
        int length = properties.getLength() > 0 ? properties.getLength() : 4;
        Duration ttl = properties.getTtl();
        if (ttl == null || ttl.isZero() || ttl.isNegative()) {
            ttl = Duration.ofSeconds(120);
        }

        SpecCaptcha captcha = new SpecCaptcha(WIDTH, HEIGHT, length);
        // 数字 + 大写字母（排除易混淆字符由库实现；校验统一大小写不敏感）
        captcha.setCharType(Captcha.TYPE_NUM_AND_UPPER);
        String rawCode = captcha.text();
        String code = rawCode == null ? "" : rawCode.trim().toUpperCase(Locale.ROOT);
        String image = captcha.toBase64();
        if (image == null) {
            image = "";
        }
        if (!image.startsWith(DATA_URL_PREFIX)) {
            image = DATA_URL_PREFIX + image;
        }

        String captchaId = UUID.randomUUID().toString();
        String hash = sha256Hex(captchaId + ":" + code);
        redis.opsForValue().set(KEY_PREFIX + captchaId, hash, ttl);
        return new IssuedCaptcha(captchaId, code, image, ttl);
    }

    /**
     * 校验并一次性消费验证码。
     *
     * <p>captchaId 非法时直接失败且不产生任何 Redis 访问；captchaId 合法时通过 Lua
     * 原子 GET+DEL 取值，无论比较结果如何该键都已被删除。Redis 异常向上抛出（fail-closed）。</p>
     */
    public boolean verifyAndConsume(String captchaId, String captchaCode) {
        if (captchaId == null || !CAPTCHA_ID_PATTERN.matcher(captchaId).matches()) {
            return false;
        }
        if (captchaCode == null) {
            return false;
        }
        String stored = redis.execute(CONSUME_SCRIPT, List.of(KEY_PREFIX + captchaId));
        if (stored == null) {
            return false;
        }
        String normalized = captchaCode.trim().toUpperCase(Locale.ROOT);
        String actual = sha256Hex(captchaId + ":" + normalized);
        return MessageDigest.isEqual(
                stored.getBytes(StandardCharsets.UTF_8),
                actual.getBytes(StandardCharsets.UTF_8));
    }

    static String sha256Hex(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }
    }
}
