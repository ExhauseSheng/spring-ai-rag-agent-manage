package com.example.ragagent.manage.admin.table;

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

import com.jayway.jsonpath.JsonPath;

/**
 * A6/A7 权限的应用级演练：表卡片运维端点只有 ADMIN 可用。
 *
 * <p>{@link TableCardAdminControllerAuthTest} 只做注解反射，证明不了链路真的生效；
 * 本类用 JWT 令牌实打 /api/admin/table-cards/*，覆盖匿名 401、普通用户 403、
 * 管理员 200 三档，口径与 EvalAdminAuthTest / AuthorizationIntegrationTest 一致。</p>
 *
 * <p>断言 403 时请求在方法安全层即被拒绝，不会进入控制器，因此不依赖 V17 表是否已建；
 * 管理员 200 档在默认关（app.table.cards.enabled=false）下走空实现，零 Milvus/DB 访问。</p>
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class TableCardAdminControllerForbiddenTest {

    @Autowired
    private MockMvc mockMvc;

    private String adminToken() throws Exception {
        MvcResult r = mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"admin\",\"password\":\"admin123\"}"))
                .andExpect(status().isOk()).andReturn();
        return "Bearer " + JsonPath.read(r.getResponse().getContentAsString(), "$.data.token");
    }

    private String userToken(String adminTok) throws Exception {
        String username = "tca" + java.util.UUID.randomUUID().toString().substring(0, 8);
        mockMvc.perform(post("/api/users").header("Authorization", adminTok)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + username + "\",\"password\":\"pass1234\",\"role\":\"USER\"}"))
                .andExpect(status().isOk());
        MvcResult login = mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + username + "\",\"password\":\"pass1234\"}"))
                .andExpect(status().isOk()).andReturn();
        return "Bearer " + JsonPath.read(login.getResponse().getContentAsString(), "$.data.token");
    }

    @Test
    void anonymousGets401() throws Exception {
        mockMvc.perform(get("/api/admin/table-cards/search").param("kbId", "1").param("q", "花名册"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/admin/table-cards/preview").param("tableId", "1"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(post("/api/admin/table-cards/reconcile").param("kbId", "1"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void nonAdminGets403OnEveryEndpoint() throws Exception {
        String user = userToken(adminToken());
        mockMvc.perform(get("/api/admin/table-cards/search").header("Authorization", user)
                        .param("kbId", "1").param("q", "花名册"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(403));
        mockMvc.perform(get("/api/admin/table-cards/preview").header("Authorization", user)
                        .param("tableId", "1"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(403));
        mockMvc.perform(post("/api/admin/table-cards/reconcile").header("Authorization", user)
                        .param("kbId", "1"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(403));
    }

    /** 反证：同一路径管理员可进（说明 403 来自角色，而非端点缺失/映射错误）。 */
    @Test
    void adminReachesEveryEndpoint() throws Exception {
        String admin = adminToken();
        mockMvc.perform(get("/api/admin/table-cards/search").header("Authorization", admin)
                        .param("kbId", "1").param("q", "花名册"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0));
        mockMvc.perform(get("/api/admin/table-cards/preview").header("Authorization", admin)
                        .param("tableId", "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0));
        mockMvc.perform(post("/api/admin/table-cards/reconcile").header("Authorization", admin)
                        .param("kbId", "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0));
    }
}
