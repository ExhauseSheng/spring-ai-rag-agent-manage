package com.example.ragagent.manage.admin.auth;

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

@SpringBootTest(properties = {
        "app.auth.captcha.enabled=false",
        "app.auth.login-rate-limit.enabled=false",
        "app.auth.captcha.issue-limit-per-minute=2"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class CaptchaDisabledCompatibilityTest {

    @Autowired
    private MockMvc mockMvc;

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
    void legacyPayloadStillWorksWhenCaptchaDisabled() throws Exception {
        mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"admin\",\"password\":\"admin123\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.token").isNotEmpty());
    }

    @Test
    void extraCaptchaFieldsAreIgnoredWhenDisabled() throws Exception {
        mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"admin\",\"password\":\"admin123\","
                                + "\"captchaId\":\"bogus\",\"captchaCode\":\"ZZZZ\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.token").isNotEmpty());
    }

    @Test
    void captchaEndpointStillAvailableAndRateLimitedWhenDisabled() throws Exception {
        mockMvc.perform(get("/api/auth/captcha")).andExpect(status().isOk());
        mockMvc.perform(get("/api/auth/captcha")).andExpect(status().isOk());
        // 拉图限流始终生效，不随 login-rate-limit.enabled 关闭
        mockMvc.perform(get("/api/auth/captcha"))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value(429));
    }
}
