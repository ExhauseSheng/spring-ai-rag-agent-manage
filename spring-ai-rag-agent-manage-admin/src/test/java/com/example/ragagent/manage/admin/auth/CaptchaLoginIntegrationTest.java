package com.example.ragagent.manage.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import com.example.ragagent.manage.admin.auth.captcha.CaptchaService;
import com.example.ragagent.manage.admin.auth.captcha.IssuedCaptcha;
import com.jayway.jsonpath.JsonPath;

@SpringBootTest(properties = {
        "app.auth.captcha.enabled=true",
        "app.auth.login-rate-limit.enabled=true"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class CaptchaLoginIntegrationTest {

    private static final String DEFAULT_PASSWORD = "admin123";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private CaptchaService captchaService;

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

    private static String body(String username, String password, String captchaId, String captchaCode) {
        StringBuilder sb = new StringBuilder("{");
        sb.append("\"username\":\"").append(username).append("\",");
        sb.append("\"password\":\"").append(password).append("\"");
        if (captchaId != null) {
            sb.append(",\"captchaId\":\"").append(captchaId).append("\"");
        }
        if (captchaCode != null) {
            sb.append(",\"captchaCode\":\"").append(captchaCode).append("\"");
        }
        sb.append("}");
        return sb.toString();
    }

    private MockHttpServletRequestBuilder loginRequest(String json, String remoteAddr) {
        MockHttpServletRequestBuilder builder = post("/api/auth/login")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json);
        if (remoteAddr != null) {
            builder.with(request -> {
                request.setRemoteAddr(remoteAddr);
                return request;
            });
        }
        return builder;
    }

    @Test
    void loginWithValidCaptchaSucceeds() throws Exception {
        IssuedCaptcha captcha = captchaService.issue();
        MvcResult result = mockMvc.perform(loginRequest(
                        body("admin", DEFAULT_PASSWORD, captcha.captchaId(), captcha.code()), null))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.token").isNotEmpty())
                .andExpect(jsonPath("$.data.user.username").value("admin"))
                .andReturn();
        String token = JsonPath.read(result.getResponse().getContentAsString(), "$.data.token");
        mockMvc.perform(get("/api/auth/me").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.username").value("admin"));
    }

    @Test
    void missingCaptcha400() throws Exception {
        mockMvc.perform(loginRequest(body("admin", DEFAULT_PASSWORD, null, null), null))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message").value("请输入验证码"));
    }

    @Test
    void wrongCaptcha400AndConsumed() throws Exception {
        IssuedCaptcha captcha = captchaService.issue();
        String wrong = captcha.code().equals("AAAA") ? "BBBB" : "AAAA";
        mockMvc.perform(loginRequest(body("admin", DEFAULT_PASSWORD, captcha.captchaId(), wrong), null))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message").value("验证码错误或已过期，请刷新后重试"));
        assertThat(redis.hasKey("auth:captcha:" + captcha.captchaId())).isFalse();
        // 旧码已被消费，即使改传正确 code 也必须失败
        mockMvc.perform(loginRequest(body("admin", DEFAULT_PASSWORD, captcha.captchaId(), captcha.code()), null))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400));
    }

    @Test
    void replay400() throws Exception {
        IssuedCaptcha captcha = captchaService.issue();
        mockMvc.perform(loginRequest(body("admin", DEFAULT_PASSWORD, captcha.captchaId(), captcha.code()), null))
                .andExpect(status().isOk());
        mockMvc.perform(loginRequest(body("admin", DEFAULT_PASSWORD, captcha.captchaId(), captcha.code()), null))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400));
    }

    @Test
    void expiredCaptcha400() throws Exception {
        IssuedCaptcha captcha = captchaService.issue();
        redis.delete("auth:captcha:" + captcha.captchaId());
        mockMvc.perform(loginRequest(body("admin", DEFAULT_PASSWORD, captcha.captchaId(), captcha.code()), null))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("验证码错误或已过期，请刷新后重试"));
    }

    @Test
    void malformedCaptchaId400() throws Exception {
        mockMvc.perform(loginRequest(body("admin", DEFAULT_PASSWORD, "../../x", "AAAA"), null))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("验证码错误或已过期，请刷新后重试"));
    }

    @Test
    void wrongPassword401WithUnifiedMessage() throws Exception {
        IssuedCaptcha captcha = captchaService.issue();
        mockMvc.perform(loginRequest(body("admin", "wrong-password", captcha.captchaId(), captcha.code()), null))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(401))
                .andExpect(jsonPath("$.message").value("用户名或密码错误"));
    }

    @Test
    void unknownUser401SameAsWrongPassword() throws Exception {
        IssuedCaptcha captcha = captchaService.issue();
        mockMvc.perform(loginRequest(body("ghost-user", "whatever", captcha.captchaId(), captcha.code()), null))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(401))
                .andExpect(jsonPath("$.message").value("用户名或密码错误"));
    }

    @Test
    void captchaFailureDoesNotIncrementUserCounter() throws Exception {
        IssuedCaptcha captcha = captchaService.issue();
        String wrong = captcha.code().equals("AAAA") ? "BBBB" : "AAAA";
        mockMvc.perform(loginRequest(body("admin", DEFAULT_PASSWORD, captcha.captchaId(), wrong), null))
                .andExpect(status().isBadRequest());
        assertThat(redis.hasKey("auth:login:fail:user:admin")).isFalse();
        assertThat(redis.opsForValue().get("auth:login:fail:ip:127.0.0.1")).isEqualTo("1");
    }

    @Test
    void successClearsUserCounterButKeepsIpCounter() throws Exception {
        // 先验证码通过 + 密码错误 1 次 → 账号计数 1
        IssuedCaptcha first = captchaService.issue();
        mockMvc.perform(loginRequest(body("admin", "wrong-password", first.captchaId(), first.code()), null))
                .andExpect(status().isUnauthorized());
        assertThat(redis.opsForValue().get("auth:login:fail:user:admin")).isEqualTo("1");
        assertThat(redis.opsForValue().get("auth:login:fail:ip:127.0.0.1")).isEqualTo("1");

        // 再正确登录 → 账号计数清零，IP 计数保留
        IssuedCaptcha second = captchaService.issue();
        mockMvc.perform(loginRequest(body("admin", DEFAULT_PASSWORD, second.captchaId(), second.code()), null))
                .andExpect(status().isOk());
        assertThat(redis.hasKey("auth:login:fail:user:admin")).isFalse();
        assertThat(redis.opsForValue().get("auth:login:fail:ip:127.0.0.1")).isEqualTo("1");
    }

    @Test
    void ipFailureLimitReturns429At30AndBlocksEvenValidCredentials() throws Exception {
        String ip = "10.0.0.9";
        for (int i = 1; i <= 29; i++) {
            mockMvc.perform(loginRequest(body("admin", DEFAULT_PASSWORD, null, null), ip))
                    .andExpect(status().isBadRequest());
        }
        mockMvc.perform(loginRequest(body("admin", DEFAULT_PASSWORD, null, null), ip))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value(429))
                .andExpect(jsonPath("$.message").value(containsString("分钟后再试")));

        // 封禁期内即使密码/验证码都正确也返回 429（且不消费验证码）
        IssuedCaptcha captcha = captchaService.issue();
        mockMvc.perform(loginRequest(body("admin", DEFAULT_PASSWORD, captcha.captchaId(), captcha.code()), ip))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value(429));
        assertThat(redis.hasKey("auth:captcha:" + captcha.captchaId())).isTrue();
    }

    @Test
    void userFailureLimitReturns429At10AndBlocksEvenValidPassword() throws Exception {
        String ip = "10.0.0.10";
        for (int i = 1; i <= 9; i++) {
            IssuedCaptcha captcha = captchaService.issue();
            mockMvc.perform(loginRequest(body("admin", "wrong-password", captcha.captchaId(), captcha.code()), ip))
                    .andExpect(status().isUnauthorized());
        }
        IssuedCaptcha tenth = captchaService.issue();
        mockMvc.perform(loginRequest(body("admin", "wrong-password", tenth.captchaId(), tenth.code()), ip))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value(429))
                .andExpect(jsonPath("$.message").value(containsString("分钟后再试")));

        // 封禁期内正确密码也 429
        IssuedCaptcha valid = captchaService.issue();
        mockMvc.perform(loginRequest(body("admin", DEFAULT_PASSWORD, valid.captchaId(), valid.code()), ip))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value(429));
        assertThat(redis.hasKey("auth:login:block:user:admin")).isTrue();
    }
}
