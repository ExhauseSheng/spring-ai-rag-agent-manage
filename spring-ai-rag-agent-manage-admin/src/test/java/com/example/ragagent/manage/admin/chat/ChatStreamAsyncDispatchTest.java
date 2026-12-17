package com.example.ragagent.manage.admin.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import com.jayway.jsonpath.JsonPath;

/**
 * P1.1-D1 回归：SecurityConfig 必须放行 ASYNC/ERROR 分派。
 *
 * <p>根因：SseEmitter.complete() 后 Spring MVC 触发第二次 ASYNC dispatch 再次进入安全过滤链；
 * 若被 {@code anyRequest().authenticated()} 拦截，响应已提交无法正常收尾，前端 SSE 读不到 EOF。</p>
 *
 * <p>用测试探针控制器（返回真实 SseEmitter，发一个事件后 complete）复现该分派，不依赖
 * Milvus/Ollama/LLM；同时断言原始 REQUEST 未认证仍返回 401，证明放行的只是二次分派。</p>
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(ChatStreamAsyncDispatchTest.ProbeConfig.class)
class ChatStreamAsyncDispatchTest {

    @Autowired
    private MockMvc mockMvc;

    @TestConfiguration
    static class ProbeConfig {
        @Bean
        ProbeController probeController() {
            return new ProbeController();
        }
    }

    /** 最小 SSE 探针：模拟 chat/stream 的 SseEmitter 生命周期（不改业务代码）。 */
    @RestController
    static class ProbeController {

        private static final java.util.concurrent.ExecutorService SSE_WORKER =
                Executors.newSingleThreadExecutor(r -> {
                    Thread t = new Thread(r, "sse-probe");
                    t.setDaemon(true);
                    return t;
                });

        @GetMapping("/api/__test__/sse-probe")
        public SseEmitter probe() {
            SseEmitter emitter = new SseEmitter(10_000L);
            SSE_WORKER.execute(() -> {
                try {
                    TimeUnit.MILLISECONDS.sleep(50);
                    emitter.send(SseEmitter.event().name("delta")
                            .data("{\"content\":\"ok\"}", MediaType.APPLICATION_JSON));
                    emitter.complete();
                } catch (Exception ignored) {
                    // 探针尽力完成即可
                }
            });
            return emitter;
        }
    }

    private String adminToken() throws Exception {
        MvcResult result = mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"admin\",\"password\":\"admin123\"}"))
                .andExpect(status().isOk())
                .andReturn();
        return "Bearer " + JsonPath.read(result.getResponse().getContentAsString(), "$.data.token");
    }

    @Test
    void asyncDispatchAfterSseCompleteIsPermittedAndFinishes200() throws Exception {
        MvcResult initial = mockMvc.perform(get("/api/__test__/sse-probe")
                        .header("Authorization", adminToken()))
                .andExpect(request().asyncStarted())
                .andReturn();

        MvcResult finished = mockMvc.perform(asyncDispatch(initial)).andReturn();

        assertThat(finished.getResponse().getStatus())
                .as("SseEmitter 完成后的 ASYNC dispatch 不应被安全链拦截（旧缺陷会 401/403 或已提交后异常）")
                .isEqualTo(200);
        assertThat(finished.getResponse().getContentAsString())
                .contains("event:delta")
                .contains("ok");
    }

    @Test
    void originalRequestStillRequiresAuthentication() throws Exception {
        mockMvc.perform(get("/api/__test__/sse-probe"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(401));
    }
}