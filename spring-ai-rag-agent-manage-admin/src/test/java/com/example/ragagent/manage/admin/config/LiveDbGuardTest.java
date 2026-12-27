package com.example.ragagent.manage.admin.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

/**
 * 线上库判定矩阵：只有「库名（大小写不敏感）精确等于 spring_ai_rag_agent_manage」才拦；
 * 其它一律 fail-open（E2E/副本库/空/畸形 URL 不能误伤）。
 */
class LiveDbGuardTest {

    private static MockEnvironment env(String allowFlag) {
        MockEnvironment environment = new MockEnvironment();
        if (allowFlag != null) {
            environment.setProperty(LiveDbGuard.ALLOW_PROPERTY, allowFlag);
        }
        return environment;
    }

    private static final String LIVE = "jdbc:mysql://localhost:3306/spring_ai_rag_agent_manage";
    private static final String LIVE_WITH_PARAMS = "jdbc:mysql://localhost:3306/spring_ai_rag_agent_manage"
            + "?createDatabaseIfNotExist=true&useUnicode=true&serverTimezone=Asia/Shanghai";

    @Test
    void extractsDatabaseNameFromJdbcUrl() {
        assertThat(LiveDbGuard.databaseName(LIVE)).isEqualTo("spring_ai_rag_agent_manage");
        assertThat(LiveDbGuard.databaseName(LIVE_WITH_PARAMS)).isEqualTo("spring_ai_rag_agent_manage");
        assertThat(LiveDbGuard.databaseName("jdbc:mysql://db:3306/b1a_1226?x=1")).isEqualTo("b1a_1226");
        assertThat(LiveDbGuard.databaseName(null)).isEmpty();
        assertThat(LiveDbGuard.databaseName("")).isEmpty();
        assertThat(LiveDbGuard.databaseName("not-a-jdbc-url")).isEmpty();
        assertThat(LiveDbGuard.databaseName("jdbc:mysql://host:3306/")).isEmpty();
    }

    @Test
    void trailingSlashDoesNotBypassTheGuard() {
        // 结尾带一个或两个 '/' 的写法仍是同一个线上库，不许 fail-open
        assertThat(LiveDbGuard.isLive("jdbc:mysql://host:3306/spring_ai_rag_agent_manage/")).isTrue();
        assertThat(LiveDbGuard.isLive("jdbc:mysql://host:3306/spring_ai_rag_agent_manage//")).isTrue();
        assertThatThrownBy(() -> LiveDbGuard.check(
                "jdbc:mysql://host:3306/spring_ai_rag_agent_manage/", env(null)))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void hostRootWithoutDatabaseNameStillFailsOpen() {
        // 纯主机根（`.../`）不是库名 → 放行（fail-open）
        assertThat(LiveDbGuard.isLive("jdbc:mysql://host:3306/")).isFalse();
        assertThat(LiveDbGuard.isLive("jdbc:mysql://host:3306///")).isFalse();
        assertThat(LiveDbGuard.databaseName("jdbc:mysql://host:3306/")).isEmpty();
    }

    @Test
    void liveDatabaseIsBlockedWithoutFlag() {
        assertThat(LiveDbGuard.isLive(LIVE)).isTrue();
        assertThatThrownBy(() -> LiveDbGuard.check(LIVE, env(null)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("spring_ai_rag_agent_manage")
                .hasMessageContaining(LiveDbGuard.ALLOW_PROPERTY);
    }

    @Test
    void liveDatabaseWithConnectionParamsIsStillBlocked() {
        assertThatThrownBy(() -> LiveDbGuard.check(LIVE_WITH_PARAMS, env(null)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Flyway");
    }

    @Test
    void isolationSuffixesAndCopiesAreAllowed() {
        for (String url : new String[] {
            "jdbc:mysql://localhost:3306/spring_ai_rag_agent_manage_test",
            "jdbc:mysql://localhost:3306/spring_ai_rag_agent_manage_e2e",
            "jdbc:mysql://localhost:3306/b1a_1226",
            "jdbc:mysql://localhost:3306/b1diag_1226",
        }) {
            assertThat(LiveDbGuard.isLive(url)).as(url).isFalse();
            LiveDbGuard.check(url, env(null)); // 不抛
        }
    }

    @Test
    void caseVariantOfLiveNameIsBlocked() {
        // Windows 上 MySQL 库名不区分大小写 → 大小写变体连的就是同一个线上库
        assertThat(LiveDbGuard.isLive("jdbc:mysql://localhost:3306/SPRING_AI_RAG_AGENT_MANAGE")).isTrue();
        assertThatThrownBy(() -> LiveDbGuard.check(
                "jdbc:mysql://localhost:3306/Spring_Ai_Rag_Agent_Manage", env(null)))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void allowFlagMustBeLiteralTrueAfterTrim() {
        assertThat(LiveDbGuard.allowLive("true")).isTrue();
        assertThat(LiveDbGuard.allowLive(" TRUE ")).isTrue();
        assertThat(LiveDbGuard.allowLive("True")).isTrue();
        assertThat(LiveDbGuard.allowLive("1")).isFalse();
        assertThat(LiveDbGuard.allowLive("yes")).isFalse();
        assertThat(LiveDbGuard.allowLive("")).isFalse();
        assertThat(LiveDbGuard.allowLive((String) null)).isFalse();
    }

    @Test
    void allowFlagLetsLiveDatabaseThrough() {
        LiveDbGuard.check(LIVE, env("TRUE")); // 不抛
    }

    @Test
    void emptyAndMalformedUrlsFailOpen() {
        LiveDbGuard.check(null, env(null));
        LiveDbGuard.check("", env(null));
        LiveDbGuard.check("jdbc:mysql://host:3306/", env(null));
        LiveDbGuard.check("garbage", env(null));
    }
}