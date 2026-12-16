package com.example.ragagent.manage.admin.auth;

import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import com.example.ragagent.manage.admin.auth.captcha.CaptchaProperties;
import com.example.ragagent.manage.admin.common.BizException;

/**
 * 登录相关限流：拉图限流、IP/账号失败计数与临时封禁。
 *
 * <p>所有 Redis 异常均向上抛出（DataAccessException），由 AuthService / CaptchaController
 * 统一转 503，绝不因 Redis 故障跳过验证码或限流（fail-closed）。</p>
 */
@Service
public class LoginRateLimitService {

    private static final Logger log = LoggerFactory.getLogger(LoginRateLimitService.class);

    private static final String ISSUE_IP_PREFIX = "auth:captcha:issue:ip:";
    private static final String FAIL_IP_PREFIX = "auth:login:fail:ip:";
    private static final String BLOCK_IP_PREFIX = "auth:login:block:ip:";
    private static final String FAIL_USER_PREFIX = "auth:login:fail:user:";
    private static final String BLOCK_USER_PREFIX = "auth:login:block:user:";

    private static final Duration ISSUE_WINDOW = Duration.ofSeconds(60);

    /**
     * INCR 与首次 PEXPIRE 原子完成，避免两步之间崩溃导致键永不过期。
     */
    private static final DefaultRedisScript<Long> INCREMENT_SCRIPT = new DefaultRedisScript<>(
            "local c = redis.call('INCR', KEYS[1])\n"
                    + "if c == 1 then redis.call('PEXPIRE', KEYS[1], ARGV[1]) end\n"
                    + "return c",
            Long.class);

    private final StringRedisTemplate redis;
    private final LoginRateLimitProperties properties;
    private final CaptchaProperties captchaProperties;

    public LoginRateLimitService(StringRedisTemplate redis,
                                 LoginRateLimitProperties properties,
                                 CaptchaProperties captchaProperties) {
        this.redis = redis;
        this.properties = properties;
        this.captchaProperties = captchaProperties;
    }

    /**
     * 拉图限流：每 IP 固定 60s 窗口；超过上限抛 429。
     * 始终生效，不受 login-rate-limit.enabled 影响。
     */
    public void checkIssueRate(String ip) {
        long count = incrementWithTtl(ISSUE_IP_PREFIX + ip, ISSUE_WINDOW);
        int limit = captchaProperties.getIssueLimitPerMinute();
        if (count > limit) {
            throw new BizException(429, "验证码获取过于频繁，请稍后再试");
        }
    }

    /**
     * 登录前封禁检查：IP 或账号任一处于封禁期 → 429，不消费验证码、不查库。
     */
    public void checkBlocked(String username, String ip) {
        if (!properties.isEnabled()) {
            return;
        }
        String user = normalize(username);
        Long ipTtl = redis.getExpire(BLOCK_IP_PREFIX + ip, TimeUnit.SECONDS);
        if (isBlocked(ipTtl)) {
            throw new BizException(429, blockedMessage(remainingSeconds(ipTtl, properties.getIpBlock())));
        }
        Long userTtl = redis.getExpire(BLOCK_USER_PREFIX + user, TimeUnit.SECONDS);
        if (isBlocked(userTtl)) {
            throw new BizException(429, blockedMessage(remainingSeconds(userTtl, properties.getUsernameBlock())));
        }
    }

    /**
     * 验证码缺失/失败：只累加 IP 失败计数；达阈值写 IP 封禁键并直接抛 429，否则返回由调用方抛 400。
     */
    public void onCaptchaFailure(String ip) {
        if (!properties.isEnabled()) {
            return;
        }
        long count = incrementWithTtl(FAIL_IP_PREFIX + ip, properties.getIpWindow());
        if (count >= properties.getMaxFailuresPerIp()) {
            redis.opsForValue().set(BLOCK_IP_PREFIX + ip, "1", properties.getIpBlock());
            log.warn("Login IP blocked: ip={}, scope=ip, ttlSeconds={}", ip, properties.getIpBlock().toSeconds());
            throw new BizException(429, blockedMessage(properties.getIpBlock().toSeconds()));
        }
    }

    /**
     * 验证码通过后的凭据失败：累加账号 + IP 失败计数；任一达阈值写对应封禁键并直接抛 429。
     */
    public void onCredentialFailure(String username, String ip) {
        if (!properties.isEnabled()) {
            return;
        }
        String user = normalize(username);
        long userCount = incrementWithTtl(FAIL_USER_PREFIX + user, properties.getUsernameWindow());
        long ipCount = incrementWithTtl(FAIL_IP_PREFIX + ip, properties.getIpWindow());

        boolean userHit = userCount >= properties.getMaxFailuresPerUsername();
        boolean ipHit = ipCount >= properties.getMaxFailuresPerIp();
        if (userHit) {
            redis.opsForValue().set(BLOCK_USER_PREFIX + user, "1", properties.getUsernameBlock());
            log.warn("Login user blocked: username={}, ip={}, scope=user, ttlSeconds={}",
                    user, ip, properties.getUsernameBlock().toSeconds());
        }
        if (ipHit) {
            redis.opsForValue().set(BLOCK_IP_PREFIX + ip, "1", properties.getIpBlock());
            log.warn("Login IP blocked: ip={}, scope=ip, ttlSeconds={}", ip, properties.getIpBlock().toSeconds());
        }
        if (userHit || ipHit) {
            Duration block = userHit ? properties.getUsernameBlock() : properties.getIpBlock();
            throw new BizException(429, blockedMessage(block.toSeconds()));
        }
    }

    /**
     * 登录成功：只清账号失败计数/封禁，不清 IP 计数（避免成功一次洗白 IP）。
     */
    public void onSuccess(String username) {
        if (!properties.isEnabled()) {
            return;
        }
        String user = normalize(username);
        redis.delete(List.of(FAIL_USER_PREFIX + user, BLOCK_USER_PREFIX + user));
    }

    private long incrementWithTtl(String key, Duration ttl) {
        Long count = redis.execute(INCREMENT_SCRIPT, List.of(key), String.valueOf(ttl.toMillis()));
        if (count == null) {
            throw new IllegalStateException("Redis INCR returned null");
        }
        return count;
    }

    private static boolean isBlocked(Long ttl) {
        return ttl != null && ttl != -2L;
    }

    private static long remainingSeconds(Long ttl, Duration fallback) {
        return ttl != null && ttl > 0 ? ttl : fallback.toSeconds();
    }

    private static String blockedMessage(long remainingSeconds) {
        long minutes = Math.max(1, (long) Math.ceil(remainingSeconds / 60.0));
        return "登录失败次数过多，请 " + minutes + " 分钟后再试";
    }

    /** 登录身份归一（与 AuthService.normalize 完全一致：NFKC+trim+小写）。 */
    private static String normalize(String username) {
        if (username == null) {
            return "";
        }
        return java.text.Normalizer.normalize(username.trim(), java.text.Normalizer.Form.NFKC)
                .toLowerCase(Locale.ROOT);
    }
}
