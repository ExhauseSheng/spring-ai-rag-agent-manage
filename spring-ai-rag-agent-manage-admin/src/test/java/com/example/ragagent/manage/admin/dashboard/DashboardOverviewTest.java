package com.example.ragagent.manage.admin.dashboard;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import com.example.ragagent.manage.admin.dashboard.dto.DashboardOverview;
import com.jayway.jsonpath.JsonPath;

/**
 * M5-T2 首页概览集成测试（真实 MockMvc/HTTP/Jackson/JDBC/Flyway）。
 *
 * <p>覆盖：401、零数据、admin 全量、普通用户仅创建/授权库、synthetic=1 排除、
 * 今日边界（昨天不算）、uid 前缀边界（1 vs 12）、recent 排序 + join 库名 + LIMIT 5、
 * 无权限数据不泄露。测试数据全部用本类唯一前缀/显式 id，结束后清理，不依赖库内既有数据。</p>
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class DashboardOverviewTest {

    private static final AtomicLong ID = new AtomicLong(7_400_000_000_000_000_000L);

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private DashboardService dashboardService;

    private String prefix;
    private final List<Long> kbIds = new ArrayList<>();
    private final List<Long> userIds = new ArrayList<>();
    private final List<String> sessionIds = new ArrayList<>();

    @BeforeEach
    void setUp() {
        prefix = "m5d" + UUID.randomUUID().toString().substring(0, 8);
    }

    @AfterEach
    void cleanup() {
        SecurityContextHolder.clearContext();
        for (Long kb : kbIds) {
            deleteKbQuietly(kb);
        }
        // 断言失败时可能未登记 id，按前缀兜底
        for (Long kb : jdbc.queryForList(
                "SELECT id FROM knowledge_base WHERE name LIKE ?", Long.class, prefix + "%")) {
            deleteKbQuietly(kb);
        }
        kbIds.clear();

        for (String sid : sessionIds) {
            jdbc.update("DELETE FROM ai_session WHERE id = ?", sid); // event 由 FK ON DELETE CASCADE
        }
        sessionIds.clear();

        List<Long> leftovers = jdbc.queryForList(
                "SELECT id FROM sys_user WHERE username LIKE ?", Long.class, prefix + "%");
        for (Long uid : leftovers) {
            jdbc.update("DELETE FROM kb_authorization WHERE user_id = ?", uid);
            jdbc.update("DELETE FROM sys_user WHERE id = ?", uid);
        }
        for (Long uid : userIds) {
            jdbc.update("DELETE FROM kb_authorization WHERE user_id = ?", uid);
            jdbc.update("DELETE FROM sys_user WHERE id = ?", uid);
        }
        userIds.clear();
    }

    private void deleteKbQuietly(Long kb) {
        try {
            jdbc.update("DELETE FROM document_chunk WHERE doc_id IN "
                    + "(SELECT id FROM document WHERE kb_id = ?)", kb);
            jdbc.update("DELETE FROM document WHERE kb_id = ?", kb);
            jdbc.update("DELETE FROM kb_authorization WHERE kb_id = ?", kb);
            jdbc.update("DELETE FROM kb_qa_config WHERE kb_id = ?", kb);
            jdbc.update("DELETE FROM knowledge_base WHERE id = ?", kb);
        } catch (Exception ignored) {
            // 清理尽力而为，不影响测试结论
        }
    }

    // ===================== 辅助 =====================

    private String[] adminAuth() throws Exception {
        MvcResult r = mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"admin\",\"password\":\"admin123\"}"))
                .andExpect(status().isOk()).andReturn();
        String token = "Bearer " + JsonPath.read(r.getResponse().getContentAsString(), "$.data.token");
        String id = JsonPath.read(r.getResponse().getContentAsString(), "$.data.user.id");
        return new String[] {token, id};
    }

    private String[] createUserAndLogin(String adminTok) throws Exception {
        String username = prefix + "u" + UUID.randomUUID().toString().substring(0, 6);
        MvcResult created = mockMvc.perform(post("/api/users").header("Authorization", adminTok)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + username + "\",\"password\":\"pass1234\",\"role\":\"USER\"}"))
                .andExpect(status().isOk()).andReturn();
        long uid = Long.parseLong(JsonPath.read(
                created.getResponse().getContentAsString(), "$.data.id"));
        userIds.add(uid);
        MvcResult login = mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + username + "\",\"password\":\"pass1234\"}"))
                .andExpect(status().isOk()).andReturn();
        return new String[] {
                "Bearer " + JsonPath.read(login.getResponse().getContentAsString(), "$.data.token"),
                String.valueOf(uid)};
    }

    private long insertKb(String name, long createdBy) {
        long id = ID.incrementAndGet();
        jdbc.update("INSERT INTO knowledge_base (id, name, description, created_by, created_at) "
                + "VALUES (?, ?, 'dash test', ?, NOW())", id, name, createdBy);
        kbIds.add(id);
        return id;
    }

    private void authorize(long kbId, long userId) {
        jdbc.update("INSERT INTO kb_authorization (id, kb_id, user_id) VALUES (?, ?, ?)",
                ID.incrementAndGet(), kbId, userId);
    }

    private long insertDoc(long kbId, String filename, String status, LocalDateTime createdAt) {
        long id = ID.incrementAndGet();
        jdbc.update("INSERT INTO document (id, kb_id, filename, ext, size_bytes, stored_path, status, "
                        + "fail_reason, split_strategy, split_target_length, split_overlap, "
                        + "split_heading_level, uploaded_by, created_at) "
                        + "VALUES (?, ?, ?, 'txt', 1, ?, ?, ?, 'RECURSIVE_SEPARATOR', 500, 50, 2, 1, ?)",
                id, kbId, filename, "test/" + id, status,
                "FAILED".equals(status) ? "解析失败" : null, Timestamp.valueOf(createdAt));
        return id;
    }

    private String insertSessionById(String sessionId) {
        jdbc.update("INSERT INTO ai_session (id, created_at, metadata, event_version) "
                + "VALUES (?, NOW(6), '{}', 0)", sessionId);
        sessionIds.add(sessionId);
        return sessionId;
    }

    private String insertSession(long uid, long kbId) {
        return insertSessionById("chat-" + uid + "-" + kbId);
    }

    /** timestampExpr 为测试常量（CURDATE() / DATE_SUB(...）），不接受外部输入。 */
    private void insertEvent(String sessionId, String timestampExpr, int synthetic) {
        jdbc.update("INSERT INTO ai_session_event (id, session_id, timestamp, event_type, "
                        + "message_type, message_content, payload, synthetic, metadata) "
                        + "VALUES (?, ?, " + timestampExpr + ", 'MESSAGE', 'USER', 'q', '{}', ?, '{}')",
                UUID.randomUUID().toString(), sessionId, synthetic);
    }

    private int count(String sql, Object... args) {
        Integer n = jdbc.queryForObject(sql, Integer.class, args);
        return n == null ? 0 : n;
    }

    // ===================== 用例 =====================

    @Test
    void unauthenticatedReturns401() throws Exception {
        mockMvc.perform(get("/api/dashboard/overview"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void zeroDataReturnsZerosAndEmptyArrays() throws Exception {
        String[] admin = adminAuth();
        String[] user = createUserAndLogin(admin[0]);

        mockMvc.perform(get("/api/dashboard/overview").header("Authorization", user[0]))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.kbCount").isNumber())
                .andExpect(jsonPath("$.data.kbCount").value(0))
                .andExpect(jsonPath("$.data.docCount").value(0))
                .andExpect(jsonPath("$.data.docFailedCount").value(0))
                .andExpect(jsonPath("$.data.todayQaCount").value(0))
                .andExpect(jsonPath("$.data.recentDocuments").isArray())
                .andExpect(jsonPath("$.data.recentDocuments").isEmpty())
                .andExpect(jsonPath("$.data.failedDocuments").isEmpty());
    }

    @Test
    void adminGetsGlobalCountsAndRecentJoin() throws Exception {
        String[] admin = adminAuth();
        long adminId = Long.parseLong(admin[1]);
        int baseKb = count("SELECT COUNT(*) FROM knowledge_base");
        int baseDoc = count("SELECT COUNT(*) FROM document");
        int baseFailed = count("SELECT COUNT(*) FROM document WHERE status = 'FAILED'");
        int baseToday = count("SELECT COUNT(*) FROM ai_session_event "
                + "WHERE message_type = 'USER' AND synthetic = 0 AND `timestamp` >= CURDATE()");

        long kb = insertKb(prefix + "-adminkb", adminId);
        insertDoc(kb, prefix + "-old.txt", "SUCCESS", LocalDateTime.of(2099, 1, 1, 0, 0, 0));
        insertDoc(kb, prefix + "-new.txt", "FAILED", LocalDateTime.of(2099, 1, 2, 0, 0, 0));
        String sid = insertSession(adminId, kb);
        insertEvent(sid, "CURDATE()", 0);
        insertEvent(sid, "CURDATE()", 1); // synthetic=1 必须排除

        mockMvc.perform(get("/api/dashboard/overview").header("Authorization", admin[0]))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.kbCount").isNumber())
                .andExpect(jsonPath("$.data.kbCount").value(baseKb + 1))
                .andExpect(jsonPath("$.data.docCount").value(baseDoc + 2))
                .andExpect(jsonPath("$.data.docFailedCount").value(baseFailed + 1))
                .andExpect(jsonPath("$.data.todayQaCount").isNumber())
                .andExpect(jsonPath("$.data.todayQaCount").value(baseToday + 1))
                .andExpect(jsonPath("$.data.recentDocuments.length()").value(2))
                .andExpect(jsonPath("$.data.recentDocuments[0].filename").value(prefix + "-new.txt"))
                .andExpect(jsonPath("$.data.recentDocuments[0].kbName").value(prefix + "-adminkb"))
                .andExpect(jsonPath("$.data.recentDocuments[0].status").value("FAILED"))
                .andExpect(jsonPath("$.data.recentDocuments[0].id").isString())
                .andExpect(jsonPath("$.data.recentDocuments[1].filename").value(prefix + "-old.txt"));
    }

    @Test
    void normalUserSeesOnlyAuthorizedKbsAndNoLeak() throws Exception {
        String[] admin = adminAuth();
        long adminId = Long.parseLong(admin[1]);
        String[] user = createUserAndLogin(admin[0]);
        long uid = Long.parseLong(user[1]);

        long authorized = insertKb(prefix + "-auth", adminId);
        authorize(authorized, uid);
        // created_by=uid 但未授权：规则明确只认 kb_authorization，必须不可见
        long createdByUser = insertKb(prefix + "-created", uid);
        long secret = insertKb(prefix + "-secret", adminId);

        insertDoc(authorized, prefix + "-auth-fail.txt", "FAILED", LocalDateTime.of(2099, 1, 3, 0, 0, 0));
        insertDoc(createdByUser, prefix + "-created-fail.txt", "FAILED", LocalDateTime.of(2099, 1, 4, 0, 0, 0));
        insertDoc(secret, prefix + "-secret-fail.txt", "FAILED", LocalDateTime.of(2099, 1, 5, 0, 0, 0));

        String own = insertSession(uid, authorized);
        insertEvent(own, "CURDATE()", 0);
        // 前缀边界：chat-{uid}1-... 不应被 chat-{uid}-% 命中
        String other = insertSessionById("chat-" + uid + "1-" + secret);
        insertEvent(other, "CURDATE()", 0);

        MvcResult result = mockMvc.perform(get("/api/dashboard/overview")
                        .header("Authorization", user[0]))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.kbCount").value(1))
                .andExpect(jsonPath("$.data.docCount").value(1))
                .andExpect(jsonPath("$.data.docFailedCount").value(1))
                .andExpect(jsonPath("$.data.todayQaCount").value(1))
                .andExpect(jsonPath("$.data.recentDocuments.length()").value(1))
                .andExpect(jsonPath("$.data.recentDocuments[0].filename").value(prefix + "-auth-fail.txt"))
                .andExpect(jsonPath("$.data.recentDocuments[0].kbName").value(prefix + "-auth"))
                .andExpect(jsonPath("$.data.failedDocuments.length()").value(1))
                .andExpect(jsonPath("$.data.failedDocuments[0].filename").value(prefix + "-auth-fail.txt"))
                .andReturn();

        String body = result.getResponse().getContentAsString();
        assertThat(body).as("仅授权规则：created_by=uid 未授权与无权库的文档都不得出现")
                .doesNotContain(prefix + "-created")
                .doesNotContain(prefix + "-created-fail.txt")
                .doesNotContain(prefix + "-secret")
                .doesNotContain(prefix + "-secret-fail.txt");
    }

    @Test
    void todayQaExcludesSyntheticYesterdayAndPrefixCollision() throws Exception {
        String[] admin = adminAuth();
        String[] user = createUserAndLogin(admin[0]);
        long uid = Long.parseLong(user[1]);
        long kb = insertKb(prefix + "-qa", Long.parseLong(admin[1]));
        authorize(kb, uid);
        int baseToday = count("SELECT COUNT(*) FROM ai_session_event "
                + "WHERE message_type = 'USER' AND synthetic = 0 AND `timestamp` >= CURDATE()");

        String own = insertSession(uid, kb);
        insertEvent(own, "CURDATE()", 0);                                  // 计
        insertEvent(own, "CURDATE()", 1);                                  // synthetic 排除
        insertEvent(own, "DATE_SUB(CURDATE(), INTERVAL 1 SECOND)", 0);     // 昨天排除
        String collision = insertSessionById("chat-" + uid + "9-" + kb);
        insertEvent(collision, "CURDATE()", 0);                            // 前缀不匹配，用户侧排除

        mockMvc.perform(get("/api/dashboard/overview").header("Authorization", user[0]))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.todayQaCount").isNumber())
                .andExpect(jsonPath("$.data.todayQaCount").value(1));

        // 管理员全量：自己的 1 条 + collision 的 1 条；synthetic/昨天均排除
        mockMvc.perform(get("/api/dashboard/overview").header("Authorization", admin[0]))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.todayQaCount").value(baseToday + 2));
    }

    @Test
    void todayQaPrefixBoundaryUidOneDoesNotConsumeUidTwelve() {
        long kb = insertKb(prefix + "-uid", 1L);
        String own = insertSessionById("chat-1-" + kb);
        insertEvent(own, "CURDATE()", 0);
        String other = insertSessionById("chat-12-" + kb);
        insertEvent(other, "CURDATE()", 0);

        SecurityContextHolder.getContext().setAuthentication(new TestingAuthenticationToken(
                1L, null, List.of(new SimpleGrantedAuthority("ROLE_USER"))));
        try {
            DashboardOverview overview = dashboardService.overview();
            assertThat(overview.todayQaCount())
                    .as("chat-1-% 不得吞掉 chat-12-%")
                    .isEqualTo(1);
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    @Test
    void recentDocumentsLimitFiveAndTieBreakByIdDesc() throws Exception {
        String[] admin = adminAuth();
        long adminId = Long.parseLong(admin[1]);
        long kb = insertKb(prefix + "-recent", adminId);

        insertDoc(kb, prefix + "-d1.txt", "SUCCESS", LocalDateTime.of(2099, 3, 1, 0, 0, 0));
        insertDoc(kb, prefix + "-d2.txt", "SUCCESS", LocalDateTime.of(2099, 3, 2, 0, 0, 0));
        insertDoc(kb, prefix + "-d3.txt", "SUCCESS", LocalDateTime.of(2099, 3, 3, 0, 0, 0));
        insertDoc(kb, prefix + "-d4.txt", "SUCCESS", LocalDateTime.of(2099, 3, 4, 0, 0, 0));
        // 同秒两条：先插 low 再插 high，id 递增；期望 high 在前（id DESC 兜底）
        insertDoc(kb, prefix + "-tie-low.txt", "SUCCESS", LocalDateTime.of(2099, 3, 5, 0, 0, 0));
        insertDoc(kb, prefix + "-tie-high.txt", "SUCCESS", LocalDateTime.of(2099, 3, 5, 0, 0, 0));

        mockMvc.perform(get("/api/dashboard/overview").header("Authorization", admin[0]))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.recentDocuments.length()").value(5))
                .andExpect(jsonPath("$.data.recentDocuments[0].filename").value(prefix + "-tie-high.txt"))
                .andExpect(jsonPath("$.data.recentDocuments[1].filename").value(prefix + "-tie-low.txt"))
                .andExpect(jsonPath("$.data.recentDocuments[2].filename").value(prefix + "-d4.txt"))
                .andExpect(jsonPath("$.data.recentDocuments[3].filename").value(prefix + "-d3.txt"))
                .andExpect(jsonPath("$.data.recentDocuments[4].filename").value(prefix + "-d2.txt"))
                .andExpect(jsonPath("$.data.recentDocuments[0].kbName").value(prefix + "-recent"));
    }
}