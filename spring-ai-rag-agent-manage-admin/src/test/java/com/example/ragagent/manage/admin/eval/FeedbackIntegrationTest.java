package com.example.ragagent.manage.admin.eval;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.jayway.jsonpath.JsonPath;

/**
 * G8c 集成测试：V10 表落地、普通用户提交/幂等更新、越权拒绝、ADMIN 分页与鉴权。
 * 使用 test profile 独立库（Flyway 会应用 V10）。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class FeedbackIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbc;

    private String adminToken() throws Exception {
        MvcResult r = mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"admin\",\"password\":\"admin123\"}"))
                .andExpect(status().isOk()).andReturn();
        return "Bearer " + JsonPath.read(r.getResponse().getContentAsString(), "$.data.token");
    }

    private long adminUid() throws Exception {
        MvcResult r = mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"admin\",\"password\":\"admin123\"}"))
                .andExpect(status().isOk()).andReturn();
        return Long.parseLong(JsonPath.read(r.getResponse().getContentAsString(), "$.data.user.id"));
    }

    private record UserSession(String token, long uid, String sessionId) {
    }

    private UserSession createUser(String adminTok) throws Exception {
        String username = "fb" + java.util.UUID.randomUUID().toString().substring(0, 8);
        mockMvc.perform(post("/api/users").header("Authorization", adminTok)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + username + "\",\"password\":\"pass1234\",\"role\":\"USER\"}"))
                .andExpect(status().isOk());
        MvcResult login = mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + username + "\",\"password\":\"pass1234\"}"))
                .andExpect(status().isOk()).andReturn();
        String token = "Bearer " + JsonPath.read(login.getResponse().getContentAsString(), "$.data.token");
        long uid = Long.parseLong(JsonPath.read(login.getResponse().getContentAsString(), "$.data.user.id"));
        return new UserSession(token, uid, "chat-" + uid + "-1");
    }

    private long insertTrace(long uid, String sessionId, String question) {
        long id = IdWorker.getId();
        jdbc.update("INSERT INTO qa_trace (id, session_id, kb_id, user_id, question, effective_query, "
                        + "retrieval_mode, rerank_applied, hit_count, hits_json, recall_ms, rerank_ms) "
                        + "VALUES (?,?,?,?,?,?,?,?,?,?,?,?)",
                id, sessionId, 1L, uid, question, question, "VECTOR", 0, 2, "[]", 10, 0);
        return id;
    }

    @Test
    void migrationCreatesFeedbackTableAndIndexes() {
        List<Map<String, Object>> columns = jdbc.queryForList("SHOW COLUMNS FROM qa_feedback");
        List<String> names = columns.stream().map(c -> String.valueOf(c.get("Field"))).toList();
        org.assertj.core.api.Assertions.assertThat(names)
                .contains("id", "trace_id", "session_id", "user_id", "feedback_key", "client_key",
                        "rating", "reason", "comment", "created_at", "updated_at");
        Integer index = jdbc.queryForObject(
                "SELECT COUNT(DISTINCT index_name) FROM information_schema.statistics "
                        + "WHERE table_schema = DATABASE() AND table_name='qa_feedback' "
                        + "AND index_name IN ('uk_qa_feedback_user_key','idx_qa_feedback_time',"
                        + "'idx_qa_feedback_trace','idx_qa_feedback_client')",
                Integer.class);
        org.assertj.core.api.Assertions.assertThat(index).isEqualTo(4);
    }

    @Test
    void userSubmitsOwnFeedbackAndRepeatUpdatesInPlace() throws Exception {
        String admin = adminToken();
        UserSession user = createUser(admin);
        long traceId = insertTrace(user.uid(), user.sessionId(), "反馈集成测试问题");

        MvcResult first = mockMvc.perform(post("/api/feedback")
                        .header("Authorization", user.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"traceId\":\"" + traceId + "\",\"sessionId\":\"" + user.sessionId()
                                + "\",\"rating\":\"UP\",\"reason\":\"有帮助\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.rating").value("UP"))
                .andExpect(jsonPath("$.data.traceId").value(String.valueOf(traceId)))
                .andExpect(jsonPath("$.data.feedbackKey").value("t:" + traceId))
                .andReturn();
        long feedbackId = Long.parseLong(JsonPath.read(
                first.getResponse().getContentAsString(), "$.data.id"));

        // 同一用户同一 trace 重复提交 → 更新同一行（不新增）
        mockMvc.perform(post("/api/feedback")
                        .header("Authorization", user.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"traceId\":\"" + traceId + "\",\"sessionId\":\"" + user.sessionId()
                                + "\",\"rating\":\"DOWN\",\"reason\":\"信息过时\",\"comment\":\"改一下\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.id").value(String.valueOf(feedbackId)))
                .andExpect(jsonPath("$.data.rating").value("DOWN"))
                .andExpect(jsonPath("$.data.reason").value("信息过时"));

        Integer rows = jdbc.queryForObject(
                "SELECT COUNT(*) FROM qa_feedback WHERE user_id=? AND trace_id=?",
                Integer.class, user.uid(), traceId);
        org.assertj.core.api.Assertions.assertThat(rows).isEqualTo(1);
    }

    @Test
    void noTraceFeedbackWithClientKeyIsIdempotentAndMinePrefills() throws Exception {
        String admin = adminToken();
        UserSession user = createUser(admin);
        String clientKey = "m:" + user.sessionId() + "#abcdef0123456789";

        MvcResult first = mockMvc.perform(post("/api/feedback")
                        .header("Authorization", user.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"sessionId\":\"" + user.sessionId() + "\",\"clientKey\":\""
                                + clientKey + "\",\"rating\":\"UP\",\"reason\":\"有帮助\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.feedbackKey").value(clientKey))
                .andReturn();
        String id = JsonPath.read(first.getResponse().getContentAsString(), "$.data.id");

        // UP→DOWN→UP：同一 clientKey 必须是 1 行、同一 id、最后一次评级
        mockMvc.perform(post("/api/feedback")
                        .header("Authorization", user.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"sessionId\":\"" + user.sessionId() + "\",\"clientKey\":\""
                                + clientKey + "\",\"rating\":\"DOWN\",\"reason\":\"信息过时\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.id").value(id));
        mockMvc.perform(post("/api/feedback")
                        .header("Authorization", user.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"sessionId\":\"" + user.sessionId() + "\",\"clientKey\":\""
                                + clientKey + "\",\"rating\":\"UP\",\"reason\":\"有帮助\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.id").value(id))
                .andExpect(jsonPath("$.data.rating").value("UP"));

        Integer rows = jdbc.queryForObject(
                "SELECT COUNT(*) FROM qa_feedback WHERE user_id=? AND client_key=?",
                Integer.class, user.uid(), clientKey);
        org.assertj.core.api.Assertions.assertThat(rows).isEqualTo(1);

        // 刷新后历史预显：mine 返回同一 key 的评级
        mockMvc.perform(get("/api/feedback/mine?sessionId=" + user.sessionId())
                        .header("Authorization", user.token()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").isArray())
                .andExpect(jsonPath("$.data[0].clientKey").value(clientKey))
                .andExpect(jsonPath("$.data[0].rating").value("UP"));
        mockMvc.perform(get("/api/feedback/mine?sessionId=chat-999-1")
                        .header("Authorization", user.token()))
                .andExpect(status().isForbidden());
    }

    @Test
    void changingToUpClearsPreviousReasonAndComment() throws Exception {
        String admin = adminToken();
        UserSession user = createUser(admin);
        long traceId = insertTrace(user.uid(), user.sessionId(), "改判清空原因验证");
        String clientKey = "m:" + user.sessionId() + "#e:85de8cea-9abc-43d9-ba32-8111fd872862";

        // 先 👎 + 原因 + 备注
        mockMvc.perform(post("/api/feedback")
                        .header("Authorization", user.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"traceId\":\"" + traceId + "\",\"sessionId\":\"" + user.sessionId()
                                + "\",\"clientKey\":\"" + clientKey
                                + "\",\"rating\":\"DOWN\",\"reason\":\"信息过时\",\"comment\":\"第一次评语\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.reason").value("信息过时"));
        // 再改判 👍 且不带原因/备注 → DB 必须清空
        mockMvc.perform(post("/api/feedback")
                        .header("Authorization", user.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"traceId\":\"" + traceId + "\",\"sessionId\":\"" + user.sessionId()
                                + "\",\"clientKey\":\"" + clientKey + "\",\"rating\":\"UP\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.rating").value("UP"))
                .andExpect(jsonPath("$.data.reason").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.data.comment").value(org.hamcrest.Matchers.nullValue()));

        Map<String, Object> row = jdbc.queryForMap(
                "SELECT rating, reason, comment FROM qa_feedback WHERE user_id=? AND trace_id=?",
                user.uid(), traceId);
        org.assertj.core.api.Assertions.assertThat(row.get("rating")).isEqualTo("UP");
        org.assertj.core.api.Assertions.assertThat(row.get("reason")).isNull();
        org.assertj.core.api.Assertions.assertThat(row.get("comment")).isNull();

        // mine 回显也必须是空，不是旧值
        mockMvc.perform(get("/api/feedback/mine?sessionId=" + user.sessionId())
                        .header("Authorization", user.token()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].reason").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.data[0].comment").value(org.hamcrest.Matchers.nullValue()));

        // ADMIN 列表同一行也必须回显空，不是旧值
        mockMvc.perform(get("/api/admin/feedback?page=1&size=100")
                        .header("Authorization", admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.records[?(@.traceId == '" + traceId + "')].reason")
                        .value(org.hamcrest.Matchers.contains(org.hamcrest.Matchers.nullValue())))
                .andExpect(jsonPath("$.data.records[?(@.traceId == '" + traceId + "')].comment")
                        .value(org.hamcrest.Matchers.contains(org.hamcrest.Matchers.nullValue())));
    }

    @Test
    void sameTraceWithDifferentClientKeysStaysSingleRow() throws Exception {
        // S26 P1-A 回归：无 trace 行 B → 用 B 的 clientKey 回填 T1 → 换 clientKey 再提 T1
        // 旧实现会产生 2 行（B 与新建 t:T1），修后必须 1 行且 B 的 client_key 不被覆盖。
        String admin = adminToken();
        UserSession user = createUser(admin);
        long traceId = insertTrace(user.uid(), user.sessionId(), "同 trace 多 clientKey");
        String k1 = "m:" + user.sessionId() + "#e:key00001";
        String k2 = "m:" + user.sessionId() + "#e:otherkey";
        String k3 = "m:" + user.sessionId() + "#e:thirdkey";

        // B：无 trace 提交
        mockMvc.perform(post("/api/feedback")
                        .header("Authorization", user.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"sessionId\":\"" + user.sessionId() + "\",\"clientKey\":\""
                                + k2 + "\",\"rating\":\"DOWN\",\"reason\":\"信息过时\"}"))
                .andExpect(status().isOk());
        // 用 B 的 clientKey 回填 T1（T1 尚未被占用）
        mockMvc.perform(post("/api/feedback")
                        .header("Authorization", user.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"traceId\":\"" + traceId + "\",\"sessionId\":\"" + user.sessionId()
                                + "\",\"clientKey\":\"" + k2 + "\",\"rating\":\"UP\"}"))
                .andExpect(status().isOk());
        // 同一 T1 换 clientKey 再提
        mockMvc.perform(post("/api/feedback")
                        .header("Authorization", user.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"traceId\":\"" + traceId + "\",\"sessionId\":\"" + user.sessionId()
                                + "\",\"clientKey\":\"" + k3 + "\",\"rating\":\"UP\"}"))
                .andExpect(status().isOk());

        Integer rows = jdbc.queryForObject(
                "SELECT COUNT(*) FROM qa_feedback WHERE user_id=? AND trace_id=?",
                Integer.class, user.uid(), traceId);
        org.assertj.core.api.Assertions.assertThat(rows)
                .as("同一 trace 只能有 1 行（旧实现为 2 行）")
                .isEqualTo(1);
        Map<String, Object> row = jdbc.queryForMap(
                "SELECT feedback_key, client_key FROM qa_feedback WHERE user_id=? AND trace_id=?",
                user.uid(), traceId);
        org.assertj.core.api.Assertions.assertThat(String.valueOf(row.get("feedback_key")))
                .isEqualTo("t:" + traceId);
        org.assertj.core.api.Assertions.assertThat(String.valueOf(row.get("client_key")))
                .as("client_key 首值优先，不被后续 clientKey 覆盖（应为 k2）")
                .isEqualTo(k2);
    }

    @Test
    void occupiedTraceDoesNotStealAnotherRowsClientKey() throws Exception {
        // T1 已有 canonical 行 A；B 是无 trace 的 otherkey 行。
        // 用 otherkey 再提 T1：只能更新 A，B 保持 trace=NULL、不被改写。
        String admin = adminToken();
        UserSession user = createUser(admin);
        long traceId = insertTrace(user.uid(), user.sessionId(), "占用校验");
        String k1 = "m:" + user.sessionId() + "#e:keyA0001";
        String k2 = "m:" + user.sessionId() + "#e:keyB0002";

        MvcResult a = mockMvc.perform(post("/api/feedback")
                        .header("Authorization", user.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"traceId\":\"" + traceId + "\",\"sessionId\":\"" + user.sessionId()
                                + "\",\"clientKey\":\"" + k1 + "\",\"rating\":\"DOWN\",\"reason\":\"信息过时\"}"))
                .andExpect(status().isOk()).andReturn();
        String idA = JsonPath.read(a.getResponse().getContentAsString(), "$.data.id");

        MvcResult b = mockMvc.perform(post("/api/feedback")
                        .header("Authorization", user.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"sessionId\":\"" + user.sessionId() + "\",\"clientKey\":\""
                                + k2 + "\",\"rating\":\"DOWN\",\"reason\":\"答非所问\"}"))
                .andExpect(status().isOk()).andReturn();
        String idB = JsonPath.read(b.getResponse().getContentAsString(), "$.data.id");

        mockMvc.perform(post("/api/feedback")
                        .header("Authorization", user.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"traceId\":\"" + traceId + "\",\"sessionId\":\"" + user.sessionId()
                                + "\",\"clientKey\":\"" + k2 + "\",\"rating\":\"UP\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.id").value(idA));

        Integer traceRows = jdbc.queryForObject(
                "SELECT COUNT(*) FROM qa_feedback WHERE user_id=? AND trace_id=?",
                Integer.class, user.uid(), traceId);
        org.assertj.core.api.Assertions.assertThat(traceRows).isEqualTo(1);
        Map<String, Object> aRow = jdbc.queryForMap(
                "SELECT client_key FROM qa_feedback WHERE id=?", Long.parseLong(idA));
        org.assertj.core.api.Assertions.assertThat(aRow.get("client_key")).isEqualTo(k1);
        Map<String, Object> bRow = jdbc.queryForMap(
                "SELECT trace_id, client_key, rating FROM qa_feedback WHERE id=?", Long.parseLong(idB));
        org.assertj.core.api.Assertions.assertThat(bRow.get("trace_id")).isNull();
        org.assertj.core.api.Assertions.assertThat(bRow.get("client_key")).isEqualTo(k2);
        org.assertj.core.api.Assertions.assertThat(bRow.get("rating")).isEqualTo("DOWN");
    }

    @Test
    void clientKeyRowIsBackfilledWhenTraceFree() throws Exception {
        String admin = adminToken();
        UserSession user = createUser(admin);
        long traceId = insertTrace(user.uid(), user.sessionId(), "正常回填");
        String key = "m:" + user.sessionId() + "#e:backfill01";

        MvcResult b = mockMvc.perform(post("/api/feedback")
                        .header("Authorization", user.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"sessionId\":\"" + user.sessionId() + "\",\"clientKey\":\""
                                + key + "\",\"rating\":\"DOWN\",\"reason\":\"信息过时\"}"))
                .andExpect(status().isOk()).andReturn();
        String idB = JsonPath.read(b.getResponse().getContentAsString(), "$.data.id");

        mockMvc.perform(post("/api/feedback")
                        .header("Authorization", user.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"traceId\":\"" + traceId + "\",\"sessionId\":\"" + user.sessionId()
                                + "\",\"clientKey\":\"" + key + "\",\"rating\":\"UP\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.id").value(idB))
                .andExpect(jsonPath("$.data.feedbackKey").value("t:" + traceId));

        Map<String, Object> row = jdbc.queryForMap(
                "SELECT trace_id, feedback_key, client_key, rating FROM qa_feedback WHERE id=?",
                Long.parseLong(idB));
        org.assertj.core.api.Assertions.assertThat(((Number) row.get("trace_id")).longValue())
                .isEqualTo(traceId);
        org.assertj.core.api.Assertions.assertThat(row.get("feedback_key")).isEqualTo("t:" + traceId);
        org.assertj.core.api.Assertions.assertThat(row.get("client_key")).isEqualTo(key);
        org.assertj.core.api.Assertions.assertThat(row.get("rating")).isEqualTo("UP");
    }

    @Test
    void invalidClientKeyRejectedWith400() throws Exception {
        String admin = adminToken();
        UserSession user = createUser(admin);
        mockMvc.perform(post("/api/feedback")
                        .header("Authorization", user.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"sessionId\":\"" + user.sessionId()
                                + "\",\"clientKey\":\"bad key with space\",\"rating\":\"UP\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400));
        mockMvc.perform(post("/api/feedback")
                        .header("Authorization", user.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"sessionId\":\"" + user.sessionId() + "\",\"rating\":\"UP\"}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void userCannotFeedbackSomeoneElsesTraceOrSession() throws Exception {
        String admin = adminToken();
        UserSession user = createUser(admin);
        long adminTrace = insertTrace(adminUid(), "chat-1-1", "管理员的 trace");

        mockMvc.perform(post("/api/feedback")
                        .header("Authorization", user.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"traceId\":\"" + adminTrace + "\",\"rating\":\"UP\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(403));

        mockMvc.perform(post("/api/feedback")
                        .header("Authorization", user.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"sessionId\":\"chat-999-1\",\"rating\":\"UP\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(403));
    }

    @Test
    void adminListReturnsIntPaginationAndTraceSummaryWithAuth() throws Exception {
        String admin = adminToken();
        UserSession user = createUser(admin);
        long traceId = insertTrace(user.uid(), user.sessionId(), "管理员列表里的问题");
        mockMvc.perform(post("/api/feedback")
                        .header("Authorization", user.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"traceId\":\"" + traceId + "\",\"sessionId\":\"" + user.sessionId()
                                + "\",\"rating\":\"DOWN\",\"reason\":\"引用不对\"}"))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/admin/feedback?page=1&size=20&rating=DOWN")
                        .header("Authorization", admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total").isNumber())
                .andExpect(jsonPath("$.data.size").isNumber())
                .andExpect(jsonPath("$.data.current").isNumber())
                .andExpect(jsonPath("$.data.records").isArray())
                .andExpect(jsonPath("$.data.records[?(@.traceId == '" + traceId + "')].question")
                        .value(org.hamcrest.Matchers.contains("管理员列表里的问题")))
                .andExpect(jsonPath("$.data.records[?(@.traceId == '" + traceId + "')].hitCount")
                        .value(org.hamcrest.Matchers.contains(2)));

        mockMvc.perform(get("/api/admin/feedback"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/admin/feedback").header("Authorization", user.token()))
                .andExpect(status().isForbidden());
    }
}