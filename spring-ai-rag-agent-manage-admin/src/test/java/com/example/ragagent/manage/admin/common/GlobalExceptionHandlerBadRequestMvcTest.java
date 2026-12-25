package com.example.ragagent.manage.admin.common;

import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * D2：三类"调用方写错请求"必须 400（统一响应体 code/message 可读），不落 500 兜底。
 * 照抄 {@link GlobalExceptionHandlerDisconnectMvcTest} 的 standaloneSetup 写法。
 */
class GlobalExceptionHandlerBadRequestMvcTest {

    record Payload(String name, int count) {
    }

    @RestController
    static class DemoController {
        @PostMapping("/demo/body")
        void body(@RequestBody Payload payload) {
        }

        @GetMapping("/demo/typed/{id}")
        void typed(@PathVariable Long id) {
        }

        @GetMapping("/demo/required")
        void required(@RequestParam String name) {
        }
    }

    private static MockMvc mvc() {
        return MockMvcBuilders.standaloneSetup(new DemoController())
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    @Test
    void invalidJsonBodyReturns400WithReadableMessage() throws Exception {
        mvc().perform(post("/demo/body")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\": \"x\""))   // 缺右括号，不是合法 JSON
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message").value(containsString("请求体格式错误")));
    }

    @Test
    void parameterTypeMismatchReturns400WithReadableMessage() throws Exception {
        mvc().perform(get("/demo/typed/not-a-number"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message").value(containsString("参数类型错误")))
                .andExpect(jsonPath("$.message").value(containsString("id")));
    }

    @Test
    void missingRequiredParameterReturns400WithReadableMessage() throws Exception {
        mvc().perform(get("/demo/required"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message").value(containsString("缺少必填参数")))
                .andExpect(jsonPath("$.message").value(containsString("name")));
    }
}