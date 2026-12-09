package com.example.ragagent.manage.admin.knowledge;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import com.jayway.jsonpath.JsonPath;

import java.util.UUID;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class KnowledgeBaseCrudTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbc;

    private String adminToken() throws Exception {
        MvcResult result = mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"admin\",\"password\":\"admin123\"}"))
                .andExpect(status().isOk())
                .andReturn();
        return "Bearer " + JsonPath.read(result.getResponse().getContentAsString(), "$.data.token");
    }

    private String userToken(String token) throws Exception {
        String username = "kb" + UUID.randomUUID().toString().substring(0, 8);
        mockMvc.perform(post("/api/users").header("Authorization", token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + username + "\",\"password\":\"pass1234\",\"role\":\"USER\"}"))
                .andExpect(status().isOk());
        MvcResult login = mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + username + "\",\"password\":\"pass1234\"}"))
                .andExpect(status().isOk())
                .andReturn();
        return "Bearer " + JsonPath.read(login.getResponse().getContentAsString(), "$.data.token");
    }

    private String uniqueKbName() {
        return "kb" + UUID.randomUUID().toString().substring(0, 8);
    }

    @Test
    void adminFullLifecycle() throws Exception {
        String token = adminToken();
        String name = uniqueKbName();

        MvcResult created = mockMvc.perform(post("/api/knowledge-bases")
                        .header("Authorization", token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"" + name + "\",\"description\":\"测试库\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.docCount").value(0))
                .andExpect(jsonPath("$.data.chunkCount").value(0))
                .andReturn();
        String id = JsonPath.read(created.getResponse().getContentAsString(), "$.data.id");

        mockMvc.perform(get("/api/knowledge-bases").header("Authorization", token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[?(@.name == '" + name + "')]").exists());

        mockMvc.perform(put("/api/knowledge-bases/" + id)
                        .header("Authorization", token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"" + name + "v2\",\"description\":\"改后\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.name").value(name + "v2"));

        mockMvc.perform(delete("/api/knowledge-bases/" + id).header("Authorization", token))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/knowledge-bases").header("Authorization", token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[?(@.name == '" + name + "v2')]").doesNotExist());
    }

    @Test
    void duplicateKbNamePrecheck409() throws Exception {
        String token = adminToken();
        String name = uniqueKbName();
        mockMvc.perform(post("/api/knowledge-bases").header("Authorization", token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"" + name + "\"}"))
                .andExpect(status().isOk());

        mockMvc.perform(post("/api/knowledge-bases").header("Authorization", token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"" + name + "\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(409));
    }

    @Test
    void nameRequiredAndMax50() throws Exception {
        String token = adminToken();
        mockMvc.perform(post("/api/knowledge-bases").header("Authorization", token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"description\":\"无名\"}"))
                .andExpect(status().isBadRequest());

        String longName = "x".repeat(51);
        mockMvc.perform(post("/api/knowledge-bases").header("Authorization", token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"" + longName + "\"}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void descriptionMax500() throws Exception {
        String token = adminToken();
        String desc = "d".repeat(501);
        mockMvc.perform(post("/api/knowledge-bases").header("Authorization", token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"" + uniqueKbName() + "\",\"description\":\"" + desc + "\"}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void searchFiltersByName() throws Exception {
        String token = adminToken();
        String unique1 = uniqueKbName();
        String unique2 = uniqueKbName();
        String finance = "财务制度" + unique1;
        String hr = "人事制度" + unique2;

        mockMvc.perform(post("/api/knowledge-bases").header("Authorization", token)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"" + finance + "\"}"))
                .andExpect(status().isOk());
        mockMvc.perform(post("/api/knowledge-bases").header("Authorization", token)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"" + hr + "\"}"))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/knowledge-bases?search=财务制度" + unique1)
                        .header("Authorization", token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].name").value(finance));
    }

    @Test
    void nonAdminCannotCreateUpdateDelete() throws Exception {
        String adminTok = adminToken();
        String userTok = userToken(adminTok);

        mockMvc.perform(post("/api/knowledge-bases").header("Authorization", userTok)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"" + uniqueKbName() + "\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(403));

        // 建一个库拿到 id，普通用户也不能改删
        MvcResult created = mockMvc.perform(post("/api/knowledge-bases").header("Authorization", adminTok)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"" + uniqueKbName() + "\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String id = JsonPath.read(created.getResponse().getContentAsString(), "$.data.id");

        mockMvc.perform(put("/api/knowledge-bases/" + id).header("Authorization", userTok)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"hacked\"}"))
                .andExpect(status().isForbidden());

        mockMvc.perform(delete("/api/knowledge-bases/" + id).header("Authorization", userTok))
                .andExpect(status().isForbidden());
    }

    @Test
    void userSeesOnlyAuthorizedKb() throws Exception {
        String adminTok = adminToken();
        String userTok = userToken(adminTok);

        // 从 /api/auth/me 拿到该普通用户的 id
        MvcResult me = mockMvc.perform(get("/api/auth/me").header("Authorization", userTok))
                .andExpect(status().isOk())
                .andReturn();
        String userId = JsonPath.read(me.getResponse().getContentAsString(), "$.data.id");

        String kbA = uniqueKbName();
        String kbB = uniqueKbName();
        MvcResult createdA = mockMvc.perform(post("/api/knowledge-bases").header("Authorization", adminTok)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"" + kbA + "\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String idA = JsonPath.read(createdA.getResponse().getContentAsString(), "$.data.id");
        mockMvc.perform(post("/api/knowledge-bases").header("Authorization", adminTok)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"" + kbB + "\"}"))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/knowledge-bases").header("Authorization", userTok))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[?(@.name == '" + kbA + "')]").doesNotExist())
                .andExpect(jsonPath("$.data[?(@.name == '" + kbB + "')]").doesNotExist());

        // id 从 JSON 字符串读出，写库前显式还原为 Long，保证 JDBC 参数类型稳定
        jdbc.update("INSERT INTO kb_authorization (id, kb_id, user_id) VALUES (?, ?, ?)",
                System.nanoTime(), Long.parseLong(idA), Long.parseLong(userId));

        mockMvc.perform(get("/api/knowledge-bases").header("Authorization", userTok))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[?(@.name == '" + kbA + "')]").exists())
                .andExpect(jsonPath("$.data[?(@.name == '" + kbB + "')]").doesNotExist());
    }
}
