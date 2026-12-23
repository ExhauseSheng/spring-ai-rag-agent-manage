package com.example.ragagent.manage.admin.common;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.request.async.AsyncRequestNotUsableException;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/** S44：MockMvc 级断连断言（S43 P2-3），确认异常经 Spring 解析到 handler 且不 500。 */
class GlobalExceptionHandlerDisconnectMvcTest {

    @RestController
    static class BoomController {
        @GetMapping("/boom")
        void boom() throws AsyncRequestNotUsableException {
            throw new AsyncRequestNotUsableException("disconnected client");
        }
    }

    @Test
    void disconnectResolvesToHandlerAndDoesNotReturn500() throws Exception {
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new BoomController())
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();

        mvc.perform(get("/boom")).andExpect(status().isOk());
    }
}
