package com.example.ragagent.manage.admin.config;

import org.springframework.core.env.Environment;

/**
 * 线上库启动护栏（纯函数，无 Spring 依赖）。
 *
 * <p><b>为什么需要</b>：默认 profile 是 {@code local}，其数据源指向线上库
 * {@value #LIVE_DB}，且 {@code spring.flyway.enabled=true} —— 未显式指定 profile 的启动会连线上库
 * 并**自动执行迁移**（改线上表结构）。护栏在 EnvironmentPostProcessor 阶段拦下，早于任何
 * DataSource / Flyway。</p>
 *
 * <p><b>判定</b>：只从 JDBC URL 里取库名（{@code jdbc:mysql://host[:port]/DBNAME?params} →
 * 最后一个 {@code /} 与 {@code ?} 之间），**大小写不敏感地等于** {@value #LIVE_DB} 才拦；
 * 空 URL / 畸形 URL / 其它库一律放行（fail-open，避免误伤 E2E 与副本库）。
 * 大小写不敏感的原因：Windows 上 MySQL 库名默认不区分大小写，{@code SPRING_AI_RAG_AGENT_MANAGE}
 * 连的就是同一个线上库。</p>
 *
 * <p><b>放行</b>：环境变量或系统属性 {@code ALLOW_LIVE_DB} trim 后 equalsIgnoreCase("true")。
 * 正式部署若必须连线上库，请显式设置它。</p>
 */
public final class LiveDbGuard {

    /** 线上库名（唯一被拦的目标）。 */
    public static final String LIVE_DB = "spring_ai_rag_agent_manage";

    /** 放行开关名（环境变量与 -D 系统属性同名）。 */
    public static final String ALLOW_PROPERTY = "ALLOW_LIVE_DB";

    private LiveDbGuard() {
    }

    /**
     * 从 JDBC URL 取库名；取不到返回空串（调用方按 fail-open 处理）。
     *
     * @param url 形如 {@code jdbc:mysql://host:3306/dbname?useSSL=false}
     */
    public static String databaseName(String url) {
        if (url == null) {
            return "";
        }
        String withoutQuery = url.strip();
        int questionMark = withoutQuery.indexOf('?');
        if (questionMark >= 0) {
            withoutQuery = withoutQuery.substring(0, questionMark).strip();
        }
        int scheme = withoutQuery.indexOf("://");
        int pathStart = scheme >= 0
                ? withoutQuery.indexOf('/', scheme + 3)
                : withoutQuery.indexOf('/');
        if (pathStart < 0) {
            return "";
        }
        // 去掉尾部连续 '/'（`.../db/`、`.../db//` 仍是同一个库）；纯主机根 `.../` 仍算空库名
        String path = withoutQuery.substring(pathStart).strip();
        while (path.endsWith("/")) {
            path = path.substring(0, path.length() - 1);
        }
        if (path.isEmpty()) {
            return "";
        }
        return path.substring(path.lastIndexOf('/') + 1).strip();
    }

    /** URL 是否指向线上库（大小写不敏感精确匹配）。 */
    public static boolean isLive(String url) {
        return LIVE_DB.equalsIgnoreCase(databaseName(url));
    }

    /** 放行开关是否打开（trim + equalsIgnoreCase "true"）。 */
    public static boolean allowLive(Environment environment) {
        if (environment == null) {
            return false;
        }
        return allowLive(environment.getProperty(ALLOW_PROPERTY));
    }

    /** 放行开关原始值判定（测试直接调）。 */
    public static boolean allowLive(String rawFlag) {
        return rawFlag != null && "true".equalsIgnoreCase(rawFlag.trim());
    }

    /**
     * 命中线上库且未放行时抛出（中英双语、含库名/原因/放行方式）；否则静默返回。
     *
     * @throws IllegalStateException 命中线上库且未放行
     */
    public static void check(String url, Environment environment) {
        if (!isLive(url) || allowLive(environment)) {
            return;
        }
        String db = databaseName(url);
        throw new IllegalStateException(
                "[启动护栏/Startup Guard] 拒绝连接到线上库（Refusing to start against the LIVE database）："
                        + db + "\n"
                        + "原因/Why：该 URL 指向线上库，Spring Boot 启动时 Flyway 会自动执行迁移，"
                        + "可能改动线上表结构。\n"
                        + "  Boot runs Flyway migrations automatically at startup and would modify "
                        + "the live schema.\n"
                        + "放行/How to allow：如确需连接线上库（受控演练等），显式设置环境变量或系统属性 "
                        + ALLOW_PROPERTY + "=true 后重试。\n"
                        + "  Set " + ALLOW_PROPERTY + "=true (env var or -D) explicitly if intended.\n"
                        + "未创建任何 DataSource，也未执行任何迁移。"
                        + "（No DataSource was created and no migration was executed.）");
    }
}