package com.example.ragagent.manage.admin.auth;

import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import com.jayway.jsonpath.JsonPath;

@SpringBootTest(properties = {
        "app.auth.captcha.enabled=true",
        "app.auth.login-rate-limit.enabled=true",
        "app.auth.captcha.issue-limit-per-minute=20"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class CaptchaEndpointTest {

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
    void anonymousCaptchaReturnsImageWithoutAnswer() throws Exception {
        MvcResult result = mockMvc.perform(get("/api/auth/captcha"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.captchaId").isNotEmpty())
                .andExpect(jsonPath("$.data.image").isNotEmpty())
                .andExpect(jsonPath("$.data.expiresIn").value(120))
                .andExpect(jsonPath("$.data.length").value(4))
                .andExpect(jsonPath("$.data.answer").doesNotExist())
                .andExpect(jsonPath("$.data.captchaCode").doesNotExist())
                .andExpect(jsonPath("$.data.text").doesNotExist())
                .andExpect(jsonPath("$.data.code").doesNotExist())
                .andExpect(header().string("Cache-Control", containsString("no-store")))
                .andExpect(header().string("Pragma", containsString("no-cache")))
                .andReturn();

        String body = result.getResponse().getContentAsString();
        String captchaId = JsonPath.read(body, "$.data.captchaId");
        String image = JsonPath.read(body, "$.data.image");
        org.assertj.core.api.Assertions.assertThat(captchaId).matches("^[0-9a-f-]{36}$");
        org.assertj.core.api.Assertions.assertThat(image).startsWith("data:image/png;base64,");
    }

    @Test
    void captchaIssueRateLimitReturns429On21stEvenWithForgedXff() throws Exception {
        for (int i = 1; i <= 20; i++) {
            mockMvc.perform(get("/api/auth/captcha"))
                    .andExpect(status().isOk());
        }
        MockHttpServletRequestBuilder forged = get("/api/auth/captcha")
                .header("X-Forwarded-For", "1.2.3.4");
        mockMvc.perform(forged)
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value(429))
                .andExpect(jsonPath("$.message").value("验证码获取过于频繁，请稍后再试"));
    }
}
