package com.example.ragagent.manage.admin.auth.captcha;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 图形验证码配置（app.auth.captcha.*）。
 *
 * <p>enabled 只控制「登录是否强制要求验证码」，不关闭 /api/auth/captcha 接口与
 * CaptchaService 的生成/校验能力，便于灰度期前端先行接入与测试直接调用服务层。</p>
 */
@ConfigurationProperties(prefix = "app.auth.captcha")
public class CaptchaProperties {

    /** 生产默认开启；仅测试/应急回滚可置 false。 */
    private boolean enabled = true;

    /** 验证码有效期，默认 120s（建议 60-300s），与 Redis TTL 一致。 */
    private Duration ttl = Duration.ofSeconds(120);

    /** 验证码字符数，默认 4。 */
    private int length = 4;

    /** 每 IP 每分钟拉图上限；拉图限流始终生效，不受 login-rate-limit.enabled 影响。 */
    private int issueLimitPerMinute = 20;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public Duration getTtl() {
        return ttl;
    }

    public void setTtl(Duration ttl) {
        this.ttl = ttl;
    }

    public int getLength() {
        return length;
    }

    public void setLength(int length) {
        this.length = length;
    }

    public int getIssueLimitPerMinute() {
        return issueLimitPerMinute;
    }

    public void setIssueLimitPerMinute(int issueLimitPerMinute) {
        this.issueLimitPerMinute = issueLimitPerMinute;
    }
}
