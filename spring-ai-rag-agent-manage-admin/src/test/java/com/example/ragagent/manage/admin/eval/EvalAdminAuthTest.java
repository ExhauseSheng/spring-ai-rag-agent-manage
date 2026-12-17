package com.example.ragagent.manage.admin.eval;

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

/** G4/G11a 权限：未登录 401、非管理员 403（走 GlobalExceptionHandler）。 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class EvalAdminAuthTest {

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
        String username = "ev" + java.util.UUID.randomUUID().toString().substring(0, 8);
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
        mockMvc.perform(get("/api/admin/eval/runs"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/admin/search/traces"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/admin/eval/datasets"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void nonAdminGets403() throws Exception {
        String user = userToken(adminToken());
        mockMvc.perform(get("/api/admin/eval/runs").header("Authorization", user))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(403));
        mockMvc.perform(get("/api/admin/search/traces").header("Authorization", user))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(403));
        mockMvc.perform(get("/api/admin/eval/datasets").header("Authorization", user))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(403));
        mockMvc.perform(post("/api/admin/eval/runs").header("Authorization", user)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"datasetId\":1}"))
                .andExpect(status().isForbidden());
    }

    @Test
    void adminDatasetsListReturnsCaseCountAsNumber() throws Exception {
        String admin = adminToken();
        String name = "auth-ds-" + java.util.UUID.randomUUID().toString().substring(0, 8);
        mockMvc.perform(post("/api/admin/eval/datasets/import")
                        .header("Authorization", admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"dataset\":\"" + name + "\",\"version\":\"1\",\"questions\":["
                                + "{\"id\":\"D01\",\"difficulty\":\"direct\",\"question\":\"q\","
                                + "\"kb_id\":1,\"answer_span\":\"span\"}]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0));

        mockMvc.perform(get("/api/admin/eval/datasets").header("Authorization", admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data").isArray())
                .andExpect(jsonPath("$.data[*].name", org.hamcrest.Matchers.hasItem(name)))
                .andExpect(jsonPath("$.data[?(@.name == '" + name + "')].caseCount").value(1));
    }

    @Test
    void adminListReturnsIntPaginationAndEmptyRecords() throws Exception {
        mockMvc.perform(get("/api/admin/eval/runs?page=1&size=20")
                        .header("Authorization", adminToken()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.total").isNumber())
                .andExpect(jsonPath("$.data.size").isNumber())
                .andExpect(jsonPath("$.data.current").isNumber())
                .andExpect(jsonPath("$.data.records").isArray());
        mockMvc.perform(get("/api/admin/search/traces?page=1&size=20")
                        .header("Authorization", adminToken()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total").isNumber())
                .andExpect(jsonPath("$.data.records").isArray());
    }
}