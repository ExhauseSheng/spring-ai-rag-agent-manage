package com.example.ragagent.manage.admin.auth.captcha;

import java.time.Duration;

import com.fasterxml.jackson.annotation.JsonIgnore;

/**
 * 验证码服务层内部返回对象：含答案 code，绝不直接对外序列化。
 *
 * <p>控制器只映射为 {@code auth.dto.CaptchaView}（不含答案）。</p>
 */
public record IssuedCaptcha(String captchaId,
                            @JsonIgnore String code,
                            String image,
                            Duration ttl) {
}
