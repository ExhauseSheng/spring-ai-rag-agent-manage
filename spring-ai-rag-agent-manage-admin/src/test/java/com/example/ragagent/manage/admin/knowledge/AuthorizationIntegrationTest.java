package com.example.ragagent.manage.admin.knowledge;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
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

import java.util.UUID;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AuthorizationIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    private String adminToken() throws Exception {
        MvcResult r = mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"admin\",\"password\":\"admin123\"}"))
                .andExpect(status().isOk()).andReturn();
        return "Bearer " + JsonPath.read(r.getResponse().getContentAsString(), "$.data.token");
    }

    /** 创建一个普通用户并登录，返回 [token, userId]。 */
    private String[] createUserAndLogin(String adminTok) throws Exception {
        String username = "au" + UUID.randomUUID().toString().substring(0, 8);
        MvcResult created = mockMvc.perform(post("/api/users").header("Authorization", adminTok)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + username + "\",\"password\":\"pass1234\",\"role\":\"USER\"}"))
                .andExpect(status().isOk()).andReturn();
        // M1-001 修复后 id 以 JSON 字符串输出，避免 19 位雪花 id 精度丢失
        String userId = JsonPath.read(created.getResponse().getContentAsString(), "$.data.id");
        MvcResult login = mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + username + "\",\"password\":\"pass1234\"}"))
                .andExpect(status().isOk()).andReturn();
        String token = "Bearer " + JsonPath.read(login.getResponse().getContentAsString(), "$.data.token");
        return new String[] {token, userId};
    }

    private String createKb(String adminTok, String name) throws Exception {
        MvcResult r = mockMvc.perform(post("/api/knowledge-bases").header("Authorization", adminTok)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"" + name + "\"}"))
                .andExpect(status().isOk()).andReturn();
        return JsonPath.read(r.getResponse().getContentAsString(), "$.data.id");
    }

    @Test
    void adminCanReplaceAndReadAuthorizations() throws Exception {
        String admin = adminToken();
        String[] user1 = createUserAndLogin(admin);
        String[] user2 = createUserAndLogin(admin);
        String kbId = createKb(admin, "authkb" + UUID.randomUUID().toString().substring(0, 8));

        // userIds 以字符串形式提交（与前端 M1-001 修复后的格式一致，后端 String→Long 可转换）
        String body = "{\"userIds\":[\"" + user1[1] + "\",\"" + user2[1] + "\"]}";
        mockMvc.perform(put("/api/knowledge-bases/" + kbId + "/authorizations")
                        .header("Authorization", admin)
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0));

        mockMvc.perform(get("/api/knowledge-bases/" + kbId + "/authorizations")
                        .header("Authorization", admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(2));

        mockMvc.perform(put("/api/knowledge-bases/" + kbId + "/authorizations")
                        .header("Authorization", admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"userIds\":[\"" + user2[1] + "\"]}"))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/knowledge-bases/" + kbId + "/authorizations")
                        .header("Authorization", admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].userId").value(user2[1]));
    }

    @Test
    void authorizationVisibleWithoutRelogin() throws Exception {
        String admin = adminToken();
        String[] user = createUserAndLogin(admin);
        String userTok = user[0];
        String kbId = createKb(admin, "viskb" + UUID.randomUUID().toString().substring(0, 8));

        // 授权前：普通用户看不到该库
        mockMvc.perform(get("/api/knowledge-bases").header("Authorization", userTok))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[?(@.id == '" + kbId + "')]").doesNotExist());

        // admin 授权（普通用户不重新登录、不换 token）
        mockMvc.perform(put("/api/knowledge-bases/" + kbId + "/authorizations")
                        .header("Authorization", admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"userIds\":[" + user[1] + "]}"))
                .andExpect(status().isOk());

        // 原 token 立即可见
        mockMvc.perform(get("/api/knowledge-bases").header("Authorization", userTok))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[?(@.id == '" + kbId + "')]").exists());
    }

    @Test
    void forbiddenBodyLeaksNoKbInfo() throws Exception {
        String admin = adminToken();
        String[] user = createUserAndLogin(admin);
        String secretName = "超密薪酬方案" + UUID.randomUUID().toString().substring(0, 6);
        String kbId = createKb(admin, secretName);

        mockMvc.perform(get("/api/knowledge-bases/" + kbId + "/authorizations")
                        .header("Authorization", user[0]))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(403))
                .andExpect(content().string(org.hamcrest.Matchers.not(
                        org.hamcrest.Matchers.containsString(secretName))));
    }

    @Test
    void anonymous401AndUserForbiddenOnAdminEndpoints() throws Exception {
        String admin = adminToken();
        String[] user = createUserAndLogin(admin);
        String kbId = createKb(admin, "dualkb" + UUID.randomUUID().toString().substring(0, 8));

        // 过滤器层：匿名 → 401
        mockMvc.perform(get("/api/knowledge-bases/" + kbId + "/authorizations"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(401));
        mockMvc.perform(post("/api/knowledge-bases")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"x123456\"}"))
                .andExpect(status().isUnauthorized());

        // 方法层：普通用户 → 403
        mockMvc.perform(get("/api/knowledge-bases/" + kbId + "/authorizations")
                        .header("Authorization", user[0]))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(403));
        mockMvc.perform(put("/api/knowledge-bases/" + kbId + "/authorizations")
                        .header("Authorization", user[0])
                        .contentType(MediaType.APPLICATION_JSON).content("{\"userIds\":[]}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(403));
        mockMvc.perform(post("/api/users").header("Authorization", user[0])
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"hacker1\",\"password\":\"pass1234\",\"role\":\"USER\"}"))
                .andExpect(status().isForbidden());
    }

    @Test
    void replaceValidatesUserIdsExist() throws Exception {
        String admin = adminToken();
        String kbId = createKb(admin, "validkb" + UUID.randomUUID().toString().substring(0, 8));

        mockMvc.perform(put("/api/knowledge-bases/" + kbId + "/authorizations")
                        .header("Authorization", admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"userIds\":[999999999]}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400));
    }

    @Test
    void replaceIsTransactional() throws Exception {
        String admin = adminToken();
        String[] user = createUserAndLogin(admin);
        String kbId = createKb(admin, "txkb" + UUID.randomUUID().toString().substring(0, 8));

        // 先建立有效授权
        mockMvc.perform(put("/api/knowledge-bases/" + kbId + "/authorizations")
                        .header("Authorization", admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"userIds\":[" + user[1] + "]}"))
                .andExpect(status().isOk());

        // 含不存在 userId → 400，旧授权不被清空（整体替换回滚）
        mockMvc.perform(put("/api/knowledge-bases/" + kbId + "/authorizations")
                        .header("Authorization", admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"userIds\":[" + user[1] + ",888888888]}"))
                .andExpect(status().isBadRequest());

        mockMvc.perform(get("/api/knowledge-bases/" + kbId + "/authorizations")
                        .header("Authorization", admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1));
    }
}
