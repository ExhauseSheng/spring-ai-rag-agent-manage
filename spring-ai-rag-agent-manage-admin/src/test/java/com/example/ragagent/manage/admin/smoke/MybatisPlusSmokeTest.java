package com.example.ragagent.manage.admin.smoke;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

/**
 * V2 验证门：数据源 + 环境可用性冒烟（纯 JDBC，MP mapper 随业务任务引入）。
 */
@SpringBootTest
@ActiveProfiles("test")
class MybatisPlusSmokeTest {

    @Autowired
    private JdbcTemplate jdbc;

    @AfterEach
    void cleanup() {
        jdbc.update("DELETE FROM sys_user WHERE username = ?", "smoke");
    }

    @Test
    void insertAndPagedQueryWork() {
        jdbc.update("INSERT INTO sys_user (id, username, password, role) VALUES (?, ?, ?, ?)",
                999999L, "smoke", "x", "USER");

        Integer total = jdbc.queryForObject("SELECT COUNT(*) FROM sys_user WHERE username = ?", Integer.class, "smoke");
        assertThat(total).isEqualTo(1);

        List<Map<String, Object>> page = jdbc.queryForList(
                "SELECT id, username FROM sys_user WHERE username = ? ORDER BY id LIMIT 0, 10", "smoke");
        assertThat(page).hasSize(1);
        assertThat(page.get(0).get("username")).isEqualTo("smoke");
    }
}
