package com.example.ragagent.manage.admin.auth.dto;

/**
 * GET /api/auth/captcha 对外响应体（不含验证码答案）。
 */
public record CaptchaView(String captchaId, String image, int expiresIn, int length) {
}
