package com.example.ragagent.manage.admin.auth.captcha;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.example.ragagent.manage.admin.auth.LoginRateLimitService;
import com.example.ragagent.manage.admin.auth.dto.CaptchaView;
import com.example.ragagent.manage.admin.common.BizException;
import com.example.ragagent.manage.admin.common.Result;

import jakarta.servlet.http.HttpServletRequest;

/**
 * 公开验证码接口：GET /api/auth/captcha（匿名可访问，SecurityConfig permitAll）。
 */
@RestController
@RequestMapping("/api/auth")
public class CaptchaController {

    private static final Logger log = LoggerFactory.getLogger(CaptchaController.class);

    private final CaptchaService captchaService;
    private final LoginRateLimitService rateLimitService;

    public CaptchaController(CaptchaService captchaService, LoginRateLimitService rateLimitService) {
        this.captchaService = captchaService;
        this.rateLimitService = rateLimitService;
    }

    @GetMapping("/captcha")
    public ResponseEntity<Result<CaptchaView>> captcha(HttpServletRequest request) {
        // 只取真实来源地址，不读 X-Forwarded-For（防伪造绕过限流）
        String ip = request.getRemoteAddr();
        try {
            rateLimitService.checkIssueRate(ip);
            IssuedCaptcha issued = captchaService.issue();
            CaptchaView view = new CaptchaView(
                    issued.captchaId(),
                    issued.image(),
                    (int) issued.ttl().toSeconds(),
                    issued.code().length());
            return ResponseEntity.ok()
                    .header(HttpHeaders.CACHE_CONTROL, "no-store, no-cache, must-revalidate")
                    .header(HttpHeaders.PRAGMA, "no-cache")
                    .body(Result.ok(view));
        } catch (BizException e) {
            throw e;
        } catch (DataAccessException e) {
            log.error("Captcha issue failed due to Redis/data access error: {}", e.getClass().getSimpleName(), e);
            throw new BizException(503, "登录服务暂不可用，请稍后重试");
        }
    }
}
