package com.example.ragagent.manage.admin.knowledge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import com.jayway.jsonpath.JsonPath;

/**
 * T4 集成审查用例：知识库批量删除 + audit_log + 服务端分页。
 *
 * <p>全部经 MockMvc 走真实 HTTP 栈（JWT / PreAuthorize / Jackson / MP 物理分页 / Flyway）。
 * 事务独立性用<b>真实级联过程中的 DB 错误</b>（临时触发器 SIGNAL）验证，不用 Mock 伪造——
 * Mock 掉 delete 会让事务根本不开启，反而测不到「每条独立事务」。</p>
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class KnowledgeBaseBatchDeleteTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private ApplicationContext applicationContext;

    private final List<Long> createdKbIds = new ArrayList<>();
    private final List<Long> createdUserIds = new ArrayList<>();

    @AfterEach
    void cleanup() {
        // 触发器必须先拆：否则命中目标 id 的清理语句同样会被 SIGNAL 拦下
        jdbc.execute("DROP TRIGGER IF EXISTS t4_kb_delete_guard");
        // 兜底：按测试命名前缀清扫（防止断言失败时未登记 id 的残留）
        for (String prefix : List.of("t4kb-", "t4page-", "t4perm-", "t4order-", "t4fb-")) {
            for (Long kb : jdbc.queryForList("SELECT id FROM knowledge_base WHERE name LIKE ?", Long.class, prefix + "%")) {
                try {
                    jdbc.update("DELETE FROM document_chunk WHERE doc_id IN (SELECT id FROM document WHERE kb_id = ?)", kb);
                    jdbc.update("DELETE FROM document WHERE kb_id = ?", kb);
                    jdbc.update("DELETE FROM kb_authorization WHERE kb_id = ?", kb);
                    jdbc.update("DELETE FROM kb_qa_config WHERE kb_id = ?", kb);
                    jdbc.update("DELETE FROM knowledge_base WHERE id = ?", kb);
                } catch (Exception ignored) {
                    // 已被失败用例回滚时仍可能存在，交给下一轮/人工
                }
            }
        }
        for (Long kb : createdKbIds) {
            try {
                jdbc.update("DELETE FROM document_chunk WHERE doc_id IN (SELECT id FROM document WHERE kb_id = ?)", kb);
                jdbc.update("DELETE FROM document WHERE kb_id = ?", kb);
                jdbc.update("DELETE FROM kb_authorization WHERE kb_id = ?", kb);
                jdbc.update("DELETE FROM kb_qa_config WHERE kb_id = ?", kb);
                jdbc.update("DELETE FROM knowledge_base WHERE id = ?", kb);
            } catch (Exception ignored) {
                // 被测代码已删除时属正常
            }
        }
        createdKbIds.clear();
        for (Long uid : createdUserIds) {
            try {
                jdbc.update("DELETE FROM kb_authorization WHERE user_id = ?", uid);
                jdbc.update("DELETE FROM sys_user WHERE id = ?", uid);
            } catch (Exception ignored) {
                // 忽略
            }
        }
        createdUserIds.clear();
    }

    // ===================== 辅助 =====================

    private String adminToken() throws Exception {
        MvcResult r = mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"admin\",\"password\":\"admin123\"}"))
                .andExpect(status().isOk()).andReturn();
        return "Bearer " + JsonPath.read(r.getResponse().getContentAsString(), "$.data.token");
    }

    private String[] createUserAndLogin(String adminTok) throws Exception {
        String username = "bd" + UUID.randomUUID().toString().substring(0, 8);
        MvcResult created = mockMvc.perform(post("/api/users").header("Authorization", adminTok)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + username + "\",\"password\":\"pass1234\",\"role\":\"USER\"}"))
                .andExpect(status().isOk()).andReturn();
        String userId = JsonPath.read(created.getResponse().getContentAsString(), "$.data.id");
        createdUserIds.add(Long.parseLong(userId));
        MvcResult login = mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + username + "\",\"password\":\"pass1234\"}"))
                .andExpect(status().isOk()).andReturn();
        return new String[] {
                "Bearer " + JsonPath.read(login.getResponse().getContentAsString(), "$.data.token"), userId};
    }

    private long createKb(String adminTok, String name) throws Exception {
        MvcResult r = mockMvc.perform(post("/api/knowledge-bases").header("Authorization", adminTok)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"" + name + "\"}"))
                .andExpect(status().isOk()).andReturn();
        long id = Long.parseLong(JsonPath.read(r.getResponse().getContentAsString(), "$.data.id"));
        createdKbIds.add(id);
        return id;
    }

    private String uniqueName() {
        return "t4kb-" + UUID.randomUUID().toString().substring(0, 10);
    }

    private void insertDocument(long kbId, long docId, String storedPath) {
        jdbc.update("INSERT INTO document (id, kb_id, filename, ext, size_bytes, stored_path, status, "
                        + "split_strategy, split_target_length, split_overlap, split_heading_level, uploaded_by) "
                        + "VALUES (?, ?, 't4-doc.txt', 'txt', 3, ?, 'SUCCESS', 'RECURSIVE_SEPARATOR', 500, 50, 2, 1)",
                docId, kbId, storedPath);
    }

    private void insertChunk(long docId, long chunkId, int seq) {
        jdbc.update("INSERT INTO document_chunk (id, doc_id, seq, content, char_count, embedded) "
                + "VALUES (?, ?, ?, ?, 7, 0)", chunkId, docId, seq, "chunk-" + seq);
    }

    private int rowCount(String sql, Object... args) {
        Integer n = jdbc.queryForObject(sql, Integer.class, args);
        return n == null ? 0 : n;
    }

    private Map<String, Object> latestAuditRow(String actorUsername) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT * FROM audit_log WHERE event_type = 'KB_BATCH_DELETE' AND actor_username = ? "
                        + "ORDER BY created_at DESC LIMIT 1", actorUsername);
        assertThat(rows).as("应存在一条 KB_BATCH_DELETE 审计").hasSize(1);
        return rows.get(0);
    }

    private int auditCount(String actorUsername) {
        return rowCount("SELECT COUNT(*) FROM audit_log WHERE event_type = 'KB_BATCH_DELETE' AND actor_username = ?",
                actorUsername);
    }

    // ===================== AC1/AC2/AC3：前端契约（模板/脚本静态断言） =====================

    @Test
    void ac1_ac2_ac3_frontendContract() throws Exception {
        Path view = Paths.get("../spring-ai-rag-agent-manage-ui/src/views/knowledge/KnowledgeListView.vue");
        if (!Files.exists(view)) {
            view = Paths.get("spring-ai-rag-agent-manage-ui/src/views/knowledge/KnowledgeListView.vue");
        }
        assertThat(Files.exists(view)).as("前端 KnowledgeListView.vue 必须存在").isTrue();
        String src = Files.readString(view, StandardCharsets.UTF_8);

        // AC1：未勾选时按钮 disabled，且有 selection 列可勾选
        assertThat(src).as("AC1：按钮须绑定 selectedIds.length === 0 禁用")
                .contains(":disabled=\"selectedIds.length === 0\"");
        assertThat(src).as("AC1：须有 selection 列").contains("type=\"selection\"");

        // AC2：二次确认且显示数量
        assertThat(src).as("AC2：确认文案须带选中数量").contains("确认删除选中的 ${count} 个知识库");
        assertThat(src).as("AC2：须为阻断式确认框").contains("await ElMessageBox.confirm");

        // AC3：换页/刷新清空 selection（跨页不保留）
        assertThat(src).as("AC3：load() 内须清空 selectedIds").contains("selectedIds.value = []");
        assertThat(src).as("AC3：须调用 clearSelection").contains("clearSelection()");

        // AC4：分页回退与 total 数值化
        assertThat(src).as("AC4：须按 total 计算末页").contains("Math.ceil(total.value / PAGE_SIZE)");
        assertThat(src).as("AC4：total 须 Number() 归一").contains("Number(data.total)");
    }

    // ===================== AC5：权限与参数校验 =====================

    @Test
    void ac5_nonAdminGets403_adminGets200_emptyOrTooManyGets400() throws Exception {
        String adminTok = adminToken();
        String[] user = createUserAndLogin(adminTok);
        long kb = createKb(adminTok, uniqueName());

        // 非管理员 → 403（不能退化为 500），且数据不动
        mockMvc.perform(post("/api/knowledge-bases/batch-delete").header("Authorization", user[0])
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"ids\":[\"" + kb + "\"]}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(403));
        assertThat(rowCount("SELECT COUNT(*) FROM knowledge_base WHERE id = ?", kb))
                .as("403 时知识库不得被删除").isEqualTo(1);

        // 空数组 → 400
        mockMvc.perform(post("/api/knowledge-bases/batch-delete").header("Authorization", adminTok)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"ids\":[]}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400));

        // 缺省 / null ids → 400
        mockMvc.perform(post("/api/knowledge-bases/batch-delete").header("Authorization", adminTok)
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(post("/api/knowledge-bases/batch-delete").header("Authorization", adminTok)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"ids\":null}"))
                .andExpect(status().isBadRequest());

        // 101 条（去重后仍 101）→ 400
        StringBuilder ids101 = new StringBuilder();
        for (int i = 1; i <= 101; i++) {
            if (i > 1) {
                ids101.append(',');
            }
            ids101.append(i);
        }
        mockMvc.perform(post("/api/knowledge-bases/batch-delete").header("Authorization", adminTok)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"ids\":[" + ids101 + "]}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400));
    }

    @Test
    void ac5_100IdsAfterDedupePassesCap_duplicatesCountedOnce() throws Exception {
        String adminTok = adminToken();
        long kb = createKb(adminTok, uniqueName());

        StringBuilder ids = new StringBuilder();
        for (int i = 0; i < 100; i++) {
            if (i > 0) {
                ids.append(',');
            }
            ids.append(kb);
        }
        mockMvc.perform(post("/api/knowledge-bases/batch-delete").header("Authorization", adminTok)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"ids\":[" + ids + "]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.requested").value(1))
                .andExpect(jsonPath("$.data.deleted").value(1))
                .andExpect(jsonPath("$.data.failures.length()").value(0));
    }

    @Test
    void ac5_duplicateIdsCountedOnceTotalRequestedIsDistinct() throws Exception {
        String adminTok = adminToken();
        long a = createKb(adminTok, uniqueName());
        long b = createKb(adminTok, uniqueName());

        int before = auditCount("admin");
        mockMvc.perform(post("/api/knowledge-bases/batch-delete").header("Authorization", adminTok)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"ids\":[\"" + a + "\",\"" + a + "\",\"" + b + "\",\"" + b + "\"]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.requested").value(2))
                .andExpect(jsonPath("$.data.deleted").value(2))
                .andExpect(jsonPath("$.data.failures.length()").value(0));

        assertThat(rowCount("SELECT COUNT(*) FROM knowledge_base WHERE id = ?", a)).isZero();
        assertThat(rowCount("SELECT COUNT(*) FROM knowledge_base WHERE id = ?", b)).isZero();
        assertThat(auditCount("admin")).as("重复 id 的整批仍只写 1 条审计").isEqualTo(before + 1);
    }

    /** 前端删空回退逻辑与后端空页语义对齐：越界页返回空 records + 真实 total。 */
    @Test
    void ac4_outOfRangePageReturnsEmptyRecordsWithRealTotal_forFrontendFallback() throws Exception {
        String adminTok = adminToken();
        String prefix = "t4fb-" + UUID.randomUUID().toString().substring(0, 6) + "-";
        createKb(adminTok, prefix + "x");

        // 第 5 页无数据，但 total 仍为 1 → 前端据此把 page 回退到 1
        mockMvc.perform(get("/api/knowledge-bases/page?page=5&size=20&search=" + prefix)
                        .header("Authorization", adminTok))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total").value(1))
                .andExpect(jsonPath("$.data.records.length()").value(0));
    }

    // ===================== 逐条尽力 / 事务独立 =====================

    @Test
    void partialFailure_successfulDeletesRemainCommitted_andFailuresReported() throws Exception {
        String adminTok = adminToken();
        long a = createKb(adminTok, uniqueName());
        long b = createKb(adminTok, uniqueName());
        long missing = 9_000_000_000_000_001L;

        int auditsBefore = auditCount("admin");
        mockMvc.perform(post("/api/knowledge-bases/batch-delete").header("Authorization", adminTok)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"ids\":[\"" + a + "\",\"" + missing + "\",\"" + b + "\"]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.requested").value(3))
                .andExpect(jsonPath("$.data.deleted").value(2))
                .andExpect(jsonPath("$.data.failures.length()").value(1))
                .andExpect(jsonPath("$.data.failures[0].id").value(String.valueOf(missing)))
                .andExpect(jsonPath("$.data.failures[0].code").value(404));

        assertThat(rowCount("SELECT COUNT(*) FROM knowledge_base WHERE id = ?", a)).isZero();
        assertThat(rowCount("SELECT COUNT(*) FROM knowledge_base WHERE id = ?", b)).isZero();
        assertThat(auditCount("admin")).as("整批只写 1 条审计").isEqualTo(auditsBefore + 1);

        Map<String, Object> row = latestAuditRow("admin");
        assertThat(row.get("result")).isEqualTo("PARTIAL");
        assertThat((Integer) row.get("deleted_count")).isEqualTo(2);
        assertThat((Integer) row.get("failed_count")).isEqualTo(1);
        assertThat((String) row.get("fail_detail")).contains(String.valueOf(missing));
    }

    /**
     * 核心审查点：批量方法无 @Transactional + 逐条经代理 → 每条删除独立事务。
     *
     * <p>做法：给 knowledge_base 装临时 BEFORE DELETE 触发器，只对 b 抛 SQL 异常。
     * 触发器在 b 的 deleteById 语句内失败 → b 的事务整条回滚（验证同事务内先前做的
     * document_chunk 删除也回滚）；a/c 各自独立事务正常提交。</p>
     */
    @Test
    void eachDeleteRunsInItsOwnTransaction_whenMiddleDeleteFailsAtDbLevel() throws Exception {
        String adminTok = adminToken();
        long a = createKb(adminTok, uniqueName());
        long b = createKb(adminTok, uniqueName());
        long c = createKb(adminTok, uniqueName());

        long docId = System.nanoTime();
        long chunkId = System.nanoTime() + 1;
        insertDocument(b, docId, b + "/" + docId + "/fake.txt");
        insertChunk(docId, chunkId, 1);

        jdbc.execute("CREATE TRIGGER t4_kb_delete_guard BEFORE DELETE ON knowledge_base FOR EACH ROW "
                + "BEGIN IF OLD.id = " + b + " THEN "
                + "SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'boom-on-b'; END IF; END");
        try {
            mockMvc.perform(post("/api/knowledge-bases/batch-delete").header("Authorization", adminTok)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"ids\":[\"" + a + "\",\"" + b + "\",\"" + c + "\"]}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.code").value(0))
                    .andExpect(jsonPath("$.data.deleted").value(2))
                    .andExpect(jsonPath("$.data.failures.length()").value(1))
                    .andExpect(jsonPath("$.data.failures[0].code").value(500));

            assertThat(rowCount("SELECT COUNT(*) FROM knowledge_base WHERE id = ?", a))
                    .as("第 1 条应独立提交").isZero();
            assertThat(rowCount("SELECT COUNT(*) FROM knowledge_base WHERE id = ?", c))
                    .as("第 3 条应独立提交").isZero();
            assertThat(rowCount("SELECT COUNT(*) FROM knowledge_base WHERE id = ?", b))
                    .as("第 2 条失败未被删除").isEqualTo(1);
            assertThat(rowCount("SELECT COUNT(*) FROM document WHERE kb_id = ?", b))
                    .as("第 2 条回滚后文档仍在").isEqualTo(1);
            assertThat(rowCount("SELECT COUNT(*) FROM document_chunk WHERE id = ?", chunkId))
                    .as("第 2 条同事务内已执行的分段删除应被回滚（证明单条是一个事务）").isEqualTo(1);

            assertThat(latestAuditRow("admin").get("result")).isEqualTo("PARTIAL");
        } finally {
            jdbc.execute("DROP TRIGGER IF EXISTS t4_kb_delete_guard");
        }
    }

    @Test
    void injectedDeleteIsSpringProxySoTransactionalApplies() throws Exception {
        // 批量服务注入的必须是代理：自调用 this.delete() 会绕过代理、事务失效，故这是语义前提。
        assertThat(KnowledgeBaseService.class.getMethod("delete", Long.class)
                .isAnnotationPresent(org.springframework.transaction.annotation.Transactional.class))
                .as("KnowledgeBaseService.delete 必须标注 @Transactional").isTrue();
        Object bean = applicationContext.getBean(KnowledgeBaseService.class);
        assertThat(org.springframework.aop.support.AopUtils.isAopProxy(bean))
                .as("容器解析到的 KnowledgeBaseService 必须是 Spring 代理").isTrue();
        assertThat(bean.getClass())
                .as("代理类应与原始类不同（证明经代理调用，事务生效）")
                .isNotEqualTo(KnowledgeBaseService.class);
    }

    // ===================== AC6：审计日志 =====================

    @Test
    void ac6_auditSuccessRowComplete() throws Exception {
        String adminTok = adminToken();
        long kb = createKb(adminTok, uniqueName());

        int before = auditCount("admin");
        mockMvc.perform(post("/api/knowledge-bases/batch-delete").header("Authorization", adminTok)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"ids\":[\"" + kb + "\"]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.deleted").value(1));

        assertThat(auditCount("admin")).isEqualTo(before + 1);
        Map<String, Object> row = latestAuditRow("admin");
        assertThat(row.get("result")).isEqualTo("SUCCESS");
        assertThat((Integer) row.get("deleted_count")).isEqualTo(1);
        assertThat((Integer) row.get("failed_count")).isZero();
        assertThat(row.get("fail_detail")).isNull();
        assertThat(row.get("target_type")).isEqualTo("KNOWLEDGE_BASE");
        assertThat(row.get("actor_id")).isNotNull();
        assertThat(row.get("actor_username")).isEqualTo("admin");
        assertThat(row.get("actor_role")).isEqualTo("ADMIN");
        assertThat((String) row.get("target_ids")).contains(String.valueOf(kb));
        assertThat(row.get("ip")).isNotNull();
        assertThat(row.get("cost_ms")).isNotNull();
        assertThat(row.get("created_at")).isNotNull();
    }

    @Test
    void ac6_auditAllFailIsFailResult() throws Exception {
        String adminTok = adminToken();
        long missing1 = 9_000_000_000_000_011L;
        long missing2 = 9_000_000_000_000_012L;

        int before = auditCount("admin");
        mockMvc.perform(post("/api/knowledge-bases/batch-delete").header("Authorization", adminTok)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"ids\":[\"" + missing1 + "\",\"" + missing2 + "\"]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.deleted").value(0))
                .andExpect(jsonPath("$.data.failures.length()").value(2));

        assertThat(auditCount("admin")).isEqualTo(before + 1);
        Map<String, Object> row = latestAuditRow("admin");
        assertThat(row.get("result")).isEqualTo("FAIL");
        assertThat((Integer) row.get("deleted_count")).isZero();
        assertThat((Integer) row.get("failed_count")).isEqualTo(2);
        String detail = (String) row.get("fail_detail");
        assertThat(detail).contains(String.valueOf(missing1)).contains(String.valueOf(missing2));
    }

    // ===================== 级联完整性 =====================

    @Test
    void cascadeLeavesNoResidualRowsAndDeletesStoredObject() throws Exception {
        String adminTok = adminToken();
        long kb = createKb(adminTok, uniqueName());
        long docId = System.nanoTime();
        String objectKey = kb + "/" + docId + "/" + UUID.randomUUID() + ".txt";

        Path base = Paths.get("./target/test-storage").toAbsolutePath().normalize();
        Path file = base.resolve(objectKey).normalize();
        Files.createDirectories(file.getParent());
        Files.writeString(file, "abc");
        assertThat(Files.exists(file)).isTrue();

        insertDocument(kb, docId, objectKey);
        insertChunk(docId, System.nanoTime(), 1);
        insertChunk(docId, System.nanoTime() + 1, 2);
        jdbc.update("INSERT INTO kb_authorization (id, kb_id, user_id) VALUES (?, ?, 1)", System.nanoTime(), kb);
        jdbc.update("INSERT INTO kb_qa_config (kb_id, system_prompt) VALUES (?, 'p')", kb);

        mockMvc.perform(post("/api/knowledge-bases/batch-delete").header("Authorization", adminTok)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"ids\":[\"" + kb + "\"]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.deleted").value(1));

        assertThat(rowCount("SELECT COUNT(*) FROM document_chunk WHERE doc_id = ?", docId)).isZero();
        assertThat(rowCount("SELECT COUNT(*) FROM document WHERE kb_id = ?", kb)).isZero();
        assertThat(rowCount("SELECT COUNT(*) FROM kb_authorization WHERE kb_id = ?", kb)).isZero();
        assertThat(rowCount("SELECT COUNT(*) FROM kb_qa_config WHERE kb_id = ?", kb)).isZero();
        assertThat(rowCount("SELECT COUNT(*) FROM knowledge_base WHERE id = ?", kb)).isZero();
        assertThat(Files.exists(file)).as("存储对象应被删除（无残留文件）").isFalse();
    }

    // ===================== 分页 =====================

    @Test
    void pageTotalIsJsonNumberAndSearchFilters() throws Exception {
        String adminTok = adminToken();
        String prefix = "t4page-" + UUID.randomUUID().toString().substring(0, 6) + "-";
        for (int i = 0; i < 3; i++) {
            createKb(adminTok, prefix + i);
        }

        String body = mockMvc.perform(get("/api/knowledge-bases/page?page=1&size=1&search=" + prefix)
                        .header("Authorization", adminTok))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total").value(3))
                .andExpect(jsonPath("$.data.size").value(1))
                .andExpect(jsonPath("$.data.current").value(1))
                .andExpect(jsonPath("$.data.records.length()").value(1))
                .andReturn().getResponse().getContentAsString();

        assertThat(body).contains("\"total\":3");
        assertThat(body).doesNotContain("\"total\":\"3\"");

        // 第 2 页：仍 1 条，且与第 1 页不同（物理分页真的翻页）
        mockMvc.perform(get("/api/knowledge-bases/page?page=2&size=1&search=" + prefix)
                        .header("Authorization", adminTok))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.current").value(2))
                .andExpect(jsonPath("$.data.records.length()").value(1));
    }

    @Test
    void pageTotalReflectsAuthorizationFilterForNonAdmin() throws Exception {
        String adminTok = adminToken();
        String[] user = createUserAndLogin(adminTok);
        String prefix = "t4perm-" + UUID.randomUUID().toString().substring(0, 6) + "-";
        long granted = createKb(adminTok, prefix + "granted");
        createKb(adminTok, prefix + "denied1");
        createKb(adminTok, prefix + "denied2");

        // 未授权：0 条可见（total 不是全表 3）
        mockMvc.perform(get("/api/knowledge-bases/page?page=1&size=20&search=" + prefix)
                        .header("Authorization", user[0]))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total").value(0));

        jdbc.update("INSERT INTO kb_authorization (id, kb_id, user_id) VALUES (?, ?, ?)",
                System.nanoTime(), granted, Long.parseLong(user[1]));

        // 授权 1 条：total=1，且全量接口同源
        mockMvc.perform(get("/api/knowledge-bases/page?page=1&size=20&search=" + prefix)
                        .header("Authorization", user[0]))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total").value(1))
                .andExpect(jsonPath("$.data.records[0].id").value(String.valueOf(granted)));
        mockMvc.perform(get("/api/knowledge-bases?search=" + prefix).header("Authorization", user[0]))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1));
    }

    @Test
    void pageClampsOutOfRangeParamsAndOutOfRangePageKeepsTotal() throws Exception {
        String adminTok = adminToken();
        mockMvc.perform(get("/api/knowledge-bases/page?page=0&size=10000").header("Authorization", adminTok))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.current").value(1))
                .andExpect(jsonPath("$.data.size").value(100));

        mockMvc.perform(get("/api/knowledge-bases/page?page=99999&size=20").header("Authorization", adminTok))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.current").value(99999))
                .andExpect(jsonPath("$.data.records.length()").value(0));
    }

    /**
     * 回归：新增全局 MP 分页拦截器后，ChunkService 手写 {@code .last("LIMIT ... OFFSET ...")}
     * 的分页不得被二次改写（否则会出现双重 LIMIT / 非法 SQL，分段列表直接 500）。
     */
    @Test
    void chunkListHandWrittenPaginationUnaffectedByGlobalInterceptor() throws Exception {
        String adminTok = adminToken();
        long kb = createKb(adminTok, uniqueName());
        long docId = System.nanoTime();
        insertDocument(kb, docId, kb + "/" + docId + "/c.txt");
        for (int i = 1; i <= 25; i++) {
            insertChunk(docId, System.nanoTime() + i, i);
        }

        mockMvc.perform(get("/api/documents/" + docId + "/chunks?page=1").header("Authorization", adminTok))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total").value(25))
                .andExpect(jsonPath("$.data.size").value(20))
                .andExpect(jsonPath("$.data.page").value(1))
                .andExpect(jsonPath("$.data.list.length()").value(20));

        mockMvc.perform(get("/api/documents/" + docId + "/chunks?page=2").header("Authorization", adminTok))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.page").value(2))
                .andExpect(jsonPath("$.data.list.length()").value(5));
    }

    // ===================== BD-003 复测：同秒 created_at 跨页稳定 =====================

    /**
     * BD-003 回归：{@code created_at} 是秒级 DATETIME，同秒批量建库时只按它排序是不稳定排序
     * （MySQL 不保证并列行顺序），可能跨页重复/遗漏。T5 追加 {@code id desc} 作为唯一键兜底。
     *
     * <p>做法：直接落 25 行<b>完全相同</b>的 {@code created_at}，按 10/页翻 3 页（并重复 3 轮，
     * 让 MySQL 有机会换执行计划），要求 25 个 id 恰好各出现一次。</p>
     */
    @Test
    void ac4_paginationStableWhenCreatedAtIsIdenticalAcrossRows() throws Exception {
        String adminTok = adminToken();
        String prefix = "t4tie-" + UUID.randomUUID().toString().substring(0, 6) + "-";
        for (int i = 0; i < 25; i++) {
            jdbc.update("INSERT INTO knowledge_base (id, name, description, created_by, created_at, "
                            + "default_strategy, default_target_length, default_overlap, default_heading_level) "
                            + "VALUES (?, ?, NULL, 1, '2026-01-01 00:00:00', 'RECURSIVE_SEPARATOR', 500, 50, 2)",
                    8_800_000_000_000_000_000L + i, prefix + i);
        }
        try {
            for (int round = 1; round <= 3; round++) {
                List<String> fetched = new ArrayList<>();
                for (int pg = 1; pg <= 3; pg++) {
                    String body = mockMvc.perform(get(
                                    "/api/knowledge-bases/page?page=" + pg + "&size=10&search=" + prefix)
                                    .header("Authorization", adminTok))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.data.total").value(25))
                            .andReturn().getResponse().getContentAsString();
                    fetched.addAll(JsonPath.read(body, "$.data.records[*].id"));
                }
                assertThat(fetched).as("第 " + round + " 轮：3 页合计应取满 25 条且无重复（BD-003）")
                        .hasSize(25)
                        .doesNotHaveDuplicates();

                // 正向证明 tiebreaker 真的生效：created_at 全相同，故顺序必须严格按 id 倒序
                // （若只按 created_at 排序，InnoDB 实际会按主键升序返回，与此断言不符）
                List<String> expectedDesc = new ArrayList<>();
                for (int i = 24; i >= 0; i--) {
                    expectedDesc.add(String.valueOf(8_800_000_000_000_000_000L + i));
                }
                assertThat(fetched).as("同秒并列行必须按 id 倒序（证明 ORDER BY id DESC 已生效）")
                        .containsExactlyElementsOf(expectedDesc);
            }
        } finally {
            jdbc.update("DELETE FROM knowledge_base WHERE name LIKE ?", prefix + "%");
        }
    }

    // ===================== 审计写入失败隔离 =====================

    @Test
    void auditFailureDoesNotFailDeleteRequest() throws Exception {
        String adminTok = adminToken();
        long kb = createKb(adminTok, uniqueName());

        jdbc.execute("RENAME TABLE audit_log TO audit_log_bak");
        try {
            mockMvc.perform(post("/api/knowledge-bases/batch-delete").header("Authorization", adminTok)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"ids\":[\"" + kb + "\"]}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.code").value(0))
                    .andExpect(jsonPath("$.data.deleted").value(1));
            assertThat(rowCount("SELECT COUNT(*) FROM knowledge_base WHERE id = ?", kb))
                    .as("审计表不可写时，删除仍须成功").isZero();
        } finally {
            jdbc.execute("RENAME TABLE audit_log_bak TO audit_log");
        }
    }
}
