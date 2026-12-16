package com.example.ragagent.manage.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.ActiveProfiles;

import com.example.ragagent.manage.admin.common.BizException;

@SpringBootTest(properties = {
        "app.auth.login-rate-limit.enabled=true",
        "app.auth.login-rate-limit.max-failures-per-ip=3",
        "app.auth.login-rate-limit.max-failures-per-username=2",
        "app.auth.login-rate-limit.ip-block=5m",
        "app.auth.login-rate-limit.username-block=6m",
        "app.auth.captcha.issue-limit-per-minute=2"
})
@ActiveProfiles("test")
class LoginRateLimitTest {

    @Autowired
    private LoginRateLimitService service;

    @Autowired
    private StringRedisTemplate redis;

    @BeforeEach
    void clearKeys() {
        for (String pattern : new String[] {"auth:captcha:*", "auth:login:*"}) {
            Set<String> keys = redis.keys(pattern);
            if (keys != null && !keys.isEmpty()) {
                redis.delete(keys);
            }
        }
    }

    @Test
    void ipFailureThresholdBlocksOnThird() {
        String ip = "10.1.0.1";
        service.onCaptchaFailure(ip);
        service.onCaptchaFailure(ip);
        assertThatThrownBy(() -> service.onCaptchaFailure(ip))
                .isInstanceOf(BizException.class)
                .satisfies(e -> {
                    BizException biz = (BizException) e;
                    assertThat(biz.getStatus()).isEqualTo(429);
                    assertThat(biz.getMessage()).isEqualTo("登录失败次数过多，请 5 分钟后再试");
                });
        assertThat(redis.hasKey("auth:login:block:ip:" + ip)).isTrue();
        assertThatThrownBy(() -> service.checkBlocked("anyone", ip))
                .isInstanceOf(BizException.class)
                .satisfies(e -> assertThat(((BizException) e).getStatus()).isEqualTo(429));
    }

    @Test
    void captchaFailureDoesNotIncrementUserCounter() {
        service.onCaptchaFailure("10.1.0.2");
        assertThat(redis.hasKey("auth:login:fail:user:alice")).isFalse();
        assertThat(redis.opsForValue().get("auth:login:fail:ip:10.1.0.2")).isEqualTo("1");
    }

    @Test
    void credentialFailureIncrementsUserAndIpAndBlocksAtThreshold() {
        service.onCredentialFailure("Alice", "10.1.0.3");
        assertThat(redis.opsForValue().get("auth:login:fail:user:alice")).isEqualTo("1");
        assertThat(redis.opsForValue().get("auth:login:fail:ip:10.1.0.3")).isEqualTo("1");

        assertThatThrownBy(() -> service.onCredentialFailure("ALICE", "10.1.0.3"))
                .isInstanceOf(BizException.class)
                .satisfies(e -> {
                    BizException biz = (BizException) e;
                    assertThat(biz.getStatus()).isEqualTo(429);
                    assertThat(biz.getMessage()).isEqualTo("登录失败次数过多，请 6 分钟后再试");
                });
        assertThat(redis.hasKey("auth:login:block:user:alice")).isTrue();
        assertThat(redis.hasKey("auth:login:block:ip:10.1.0.3")).isFalse();
    }

    @Test
    void successClearsUserCounterAndBlockButKeepsIpCounter() {
        service.onCredentialFailure("bob", "10.1.0.4");
        redis.opsForValue().set("auth:login:block:user:bob", "1", Duration.ofMinutes(5));
        service.onSuccess("  BOB ");
        assertThat(redis.hasKey("auth:login:fail:user:bob")).isFalse();
        assertThat(redis.hasKey("auth:login:block:user:bob")).isFalse();
        assertThat(redis.opsForValue().get("auth:login:fail:ip:10.1.0.4")).isEqualTo("1");
    }

    @Test
    void checkBlockedReportsCeilMinutesFromRemainingTtl() {
        String ip = "10.1.0.5";
        redis.opsForValue().set("auth:login:block:user:carol", "1", Duration.ofSeconds(30));
        assertThatThrownBy(() -> service.checkBlocked("carol", ip))
                .isInstanceOf(BizException.class)
                .satisfies(e -> {
                    BizException biz = (BizException) e;
                    assertThat(biz.getStatus()).isEqualTo(429);
                    assertThat(biz.getMessage()).isEqualTo("登录失败次数过多，请 1 分钟后再试");
                });
    }

    @Test
    void issueRateLimitActiveAndSeparateFromLoginRateLimit() {
        service.checkIssueRate("10.1.0.6");
        service.checkIssueRate("10.1.0.6");
        assertThatThrownBy(() -> service.checkIssueRate("10.1.0.6"))
                .isInstanceOf(BizException.class)
                .satisfies(e -> {
                    BizException biz = (BizException) e;
                    assertThat(biz.getStatus()).isEqualTo(429);
                    assertThat(biz.getMessage()).isEqualTo("验证码获取过于频繁，请稍后再试");
                });
    }
}
