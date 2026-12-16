package com.example.ragagent.manage.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import com.example.ragagent.manage.admin.auth.captcha.CaptchaProperties;

@SpringBootTest
@ActiveProfiles("test")
class AuthPropertiesBindingTest {

    @Autowired
    private CaptchaProperties captchaProperties;

    @Autowired
    private LoginRateLimitProperties loginRateLimitProperties;

    @Test
    void bindsCaptchaAndRateLimitDefaults() {
        // test profile 显式关闭开关；其余默认值来自 application.yml
        assertThat(captchaProperties.isEnabled()).isFalse();
        assertThat(captchaProperties.getTtl()).isEqualTo(Duration.ofSeconds(120));
        assertThat(captchaProperties.getLength()).isEqualTo(4);
        assertThat(captchaProperties.getIssueLimitPerMinute()).isEqualTo(20);

        assertThat(loginRateLimitProperties.isEnabled()).isFalse();
        assertThat(loginRateLimitProperties.getMaxFailuresPerIp()).isEqualTo(30);
        assertThat(loginRateLimitProperties.getIpWindow()).isEqualTo(Duration.ofMinutes(10));
        assertThat(loginRateLimitProperties.getIpBlock()).isEqualTo(Duration.ofMinutes(10));
        assertThat(loginRateLimitProperties.getMaxFailuresPerUsername()).isEqualTo(10);
        assertThat(loginRateLimitProperties.getUsernameWindow()).isEqualTo(Duration.ofMinutes(10));
        assertThat(loginRateLimitProperties.getUsernameBlock()).isEqualTo(Duration.ofMinutes(15));
    }
}
