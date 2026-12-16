package com.example.ragagent.manage.admin.auth;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 登录失败限流配置（app.auth.login-rate-limit.*）。
 *
 * <p>enabled 仅用于测试/应急关闭「登录失败计数与封禁」；拉图限流
 * （CaptchaProperties.issueLimitPerMinute）始终生效，不随之关闭。</p>
 */
@ConfigurationProperties(prefix = "app.auth.login-rate-limit")
public class LoginRateLimitProperties {

    private boolean enabled = true;

    /** 单 IP 失败上限（窗口内）。 */
    private int maxFailuresPerIp = 30;

    /** 单 IP 失败计数窗口。 */
    private Duration ipWindow = Duration.ofMinutes(10);

    /** 单 IP 封禁时长。 */
    private Duration ipBlock = Duration.ofMinutes(10);

    /** 单账号失败上限（窗口内，仅验证码通过后累加）。 */
    private int maxFailuresPerUsername = 10;

    /** 单账号失败计数窗口。 */
    private Duration usernameWindow = Duration.ofMinutes(10);

    /** 单账号封禁时长。 */
    private Duration usernameBlock = Duration.ofMinutes(15);

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public int getMaxFailuresPerIp() {
        return maxFailuresPerIp;
    }

    public void setMaxFailuresPerIp(int maxFailuresPerIp) {
        this.maxFailuresPerIp = maxFailuresPerIp;
    }

    public Duration getIpWindow() {
        return ipWindow;
    }

    public void setIpWindow(Duration ipWindow) {
        this.ipWindow = ipWindow;
    }

    public Duration getIpBlock() {
        return ipBlock;
    }

    public void setIpBlock(Duration ipBlock) {
        this.ipBlock = ipBlock;
    }

    public int getMaxFailuresPerUsername() {
        return maxFailuresPerUsername;
    }

    public void setMaxFailuresPerUsername(int maxFailuresPerUsername) {
        this.maxFailuresPerUsername = maxFailuresPerUsername;
    }

    public Duration getUsernameWindow() {
        return usernameWindow;
    }

    public void setUsernameWindow(Duration usernameWindow) {
        this.usernameWindow = usernameWindow;
    }

    public Duration getUsernameBlock() {
        return usernameBlock;
    }

    public void setUsernameBlock(Duration usernameBlock) {
        this.usernameBlock = usernameBlock;
    }
}
