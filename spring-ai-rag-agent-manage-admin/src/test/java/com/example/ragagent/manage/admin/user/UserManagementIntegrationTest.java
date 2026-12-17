package com.example.ragagent.manage.admin.user;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import com.example.ragagent.manage.admin.user.entity.SysUser;
import com.jayway.jsonpath.JsonPath;

import java.util.UUID;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class UserManagementIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private UserMapper userMapper;

    private String adminToken() throws Exception {
        MvcResult result = mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"admin\",\"password\":\"admin123\"}"))
                .andExpect(status().isOk())
                .andReturn();
        return JsonPath.read(result.getResponse().getContentAsString(), "$.data.token");
    }

    private String bearer(String token) {
        return "Bearer " + token;
    }

    private String uniqueUsername() {
        return "u" + UUID.randomUUID().toString().substring(0, 8);
    }

    @Test
    void adminCanCreateListUpdateDeleteUser() throws Exception {
        String token = adminToken();
        String username = uniqueUsername();

        MvcResult created = mockMvc.perform(post("/api/users")
                        .header("Authorization", bearer(token))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + username + "\",\"password\":\"pass1234\",\"nickname\":\"测试\",\"role\":\"USER\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.username").value(username))
                .andReturn();
        String id = JsonPath.read(created.getResponse().getContentAsString(), "$.data.id");

        mockMvc.perform(get("/api/users").header("Authorization", bearer(token)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[?(@.username == '" + username + "')]").exists());

        mockMvc.perform(put("/api/users/" + id)
                        .header("Authorization", bearer(token))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"nickname\":\"改名\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.nickname").value("改名"));

        mockMvc.perform(delete("/api/users/" + id).header("Authorization", bearer(token)))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/users").header("Authorization", bearer(token)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[?(@.username == '" + username + "')]").doesNotExist());
    }

    @Test
    void duplicateUsernamePrecheck409() throws Exception {
        String token = adminToken();
        String username = uniqueUsername();
        String body = "{\"username\":\"" + username + "\",\"password\":\"pass1234\",\"role\":\"USER\"}";

        mockMvc.perform(post("/api/users").header("Authorization", bearer(token))
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk());

        mockMvc.perform(post("/api/users").header("Authorization", bearer(token))
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(409));
    }

    @Test
    void duplicateUsernameMapsTo409() throws Exception {
        // DB unique 约束兜底 handler：DuplicateKeyException → 409（并发场景预检漏网的路径）
        var resp = new com.example.ragagent.manage.admin.common.DuplicateKeyHandler()
                .handleDuplicate(new org.springframework.dao.DuplicateKeyException("dup"));
        org.assertj.core.api.Assertions.assertThat(resp.getStatusCode().value()).isEqualTo(409);

        // 端到端：直插制造库内已存在冲突（绕过 service 创建流程），POST 仍返回 409
        String token = adminToken();
        String username = uniqueUsername();
        SysUser bypass = new SysUser();
        bypass.setUsername(username);
        bypass.setPassword("x");
        bypass.setRole("USER");
        bypass.setStatus(1);
        userMapper.insert(bypass);

        mockMvc.perform(post("/api/users").header("Authorization", bearer(token))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + username + "\",\"password\":\"pass1234\",\"role\":\"USER\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(409));
    }

    @Test
    void passwordTooShort400() throws Exception {
        String token = adminToken();
        mockMvc.perform(post("/api/users").header("Authorization", bearer(token))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + uniqueUsername() + "\",\"password\":\"123\",\"role\":\"USER\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400));
    }

    @Test
    void nonAdminForbidden403() throws Exception {
        // 用一个已存在的普通用户登录（测试内创建）
        String token = adminToken();
        String username = uniqueUsername();
        mockMvc.perform(post("/api/users").header("Authorization", bearer(token))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + username + "\",\"password\":\"pass1234\",\"role\":\"USER\"}"))
                .andExpect(status().isOk());

        MvcResult login = mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + username + "\",\"password\":\"pass1234\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String userToken = JsonPath.read(login.getResponse().getContentAsString(), "$.data.token");

        mockMvc.perform(post("/api/users").header("Authorization", bearer(userToken))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"x123456\",\"password\":\"pass1234\",\"role\":\"USER\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(403));
    }

    @Test
    void anonymous401() throws Exception {
        mockMvc.perform(get("/api/users"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(401));
    }

    @Test
    void cannotDeleteOrDisableAdmin() throws Exception {
        String token = adminToken();
        Long adminId = jdbc.queryForObject("SELECT id FROM sys_user WHERE username='admin'", Long.class);

        mockMvc.perform(delete("/api/users/" + adminId).header("Authorization", bearer(token)))
                .andExpect(status().isBadRequest());

        mockMvc.perform(put("/api/users/" + adminId + "/status")
                        .header("Authorization", bearer(token))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":0}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void deleteCascadesAuthorization() throws Exception {
        String token = adminToken();
        String username = uniqueUsername();
        MvcResult created = mockMvc.perform(post("/api/users").header("Authorization", bearer(token))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + username + "\",\"password\":\"pass1234\",\"role\":\"USER\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String id = JsonPath.read(created.getResponse().getContentAsString(), "$.data.id");

        // id 从 JSON 字符串读出，写库前显式还原为 Long，保证 JDBC 参数类型稳定
        jdbc.update("INSERT INTO kb_authorization (id, kb_id, user_id) VALUES (?, ?, ?)",
                System.nanoTime(), 1L, Long.parseLong(id));

        mockMvc.perform(delete("/api/users/" + id).header("Authorization", bearer(token)))
                .andExpect(status().isOk());

        Integer remaining = jdbc.queryForObject(
                "SELECT COUNT(*) FROM kb_authorization WHERE user_id=?", Integer.class, Long.parseLong(id));
        org.assertj.core.api.Assertions.assertThat(remaining).isEqualTo(0);
    }

    @Test
    void resetPasswordInvalidatesOldPassword() throws Exception {
        String token = adminToken();
        String username = uniqueUsername();
        String oldPassword = "oldpass1";
        MvcResult created = mockMvc.perform(post("/api/users").header("Authorization", bearer(token))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + username + "\",\"password\":\"" + oldPassword + "\",\"role\":\"USER\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String id = JsonPath.read(created.getResponse().getContentAsString(), "$.data.id");

        MvcResult reset = mockMvc.perform(put("/api/users/" + id + "/reset-password").header("Authorization", bearer(token)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.password").isString())
                .andReturn();
        String newPassword = JsonPath.read(reset.getResponse().getContentAsString(), "$.data.password");
        org.assertj.core.api.Assertions.assertThat(newPassword)
                .as("SEC-03：重置密码应为随机生成，不是固定常量 admin123")
                .hasSizeGreaterThanOrEqualTo(12).isNotEqualTo("admin123").isNotEqualTo(oldPassword);

        mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + username + "\",\"password\":\"" + oldPassword + "\"}"))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + username + "\",\"password\":\"admin123\"}"))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + username + "\",\"password\":\"" + newPassword + "\"}"))
                .andExpect(status().isOk());
    }
}
