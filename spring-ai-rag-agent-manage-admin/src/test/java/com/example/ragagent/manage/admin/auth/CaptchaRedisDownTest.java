package com.example.ragagent.manage.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

@SpringBootTest(properties = {
        "app.auth.captcha.enabled=true",
        "app.auth.login-rate-limit.enabled=true",
        "spring.data.redis.port=1",
        "spring.data.redis.timeout=500ms",
        "spring.data.redis.connect-timeout=500ms"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class CaptchaRedisDownTest {

    @Autowired
    private MockMvc mockMvc;

    @Test
    void captchaReturns503WhenRedisUnavailable() throws Exception {
        mockMvc.perform(get("/api/auth/captcha"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value(503))
                .andExpect(jsonPath("$.message").value("登录服务暂不可用，请稍后重试"))
                .andExpect(jsonPath("$.data").doesNotExist());
    }

    @Test
    void loginReturns503AndNoTokenWhenRedisUnavailable() throws Exception {
        MvcResult result = mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"admin\",\"password\":\"admin123\","
                                + "\"captchaId\":\"3f2a6c1e-9b7d-4c2a-8f10-5d6e7a8b9c01\",\"captchaCode\":\"AAAA\"}"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value(503))
                .andExpect(jsonPath("$.message").value("登录服务暂不可用，请稍后重试"))
                .andReturn();
        assertThat(result.getResponse().getContentAsString()).doesNotContain("token");
    }
}
