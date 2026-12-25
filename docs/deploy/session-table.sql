-- 全新部署：Spring AI Session 三表（会话历史事件溯源）
--
-- 为什么单独执行：
--   这三张表由 Spring AI Session JDBC starter 拥有，不在业务 Flyway（V1–V16）里。
--   生产默认 spring.ai.session.repository.jdbc.initialize-schema=never（应用启动不做 DDL），
--   所以全新部署必须先执行本脚本，否则 /api/knowledge-bases/{kbId}/chat-session 运行期 500。
--
-- 结构来源（逐字节口径）：
--   spring-ai-session-jdbc-2.1.0.jar!/org/springframework/ai/session/jdbc/schema-mysql.sql
--   并与线上库 spring_ai_rag_agent_manage 的 ai_session / ai_session_index / ai_session_event
--   逐列/主键/索引比对一致（2026-12-25，只读 SHOW CREATE TABLE）。
--
-- 幂等：三条 CREATE TABLE 均为 IF NOT EXISTS，索引内联在主键定义里，
--   重复执行两次不报错、不改已有表（脚本本身即 starter 的 always 模式脚本）。
--
-- 执行（在目标业务库上）：
--   mysql -h <host> -u <user> -p <database> < docs/deploy/session-table.sql
--   或在客户端里先 USE <database>; 再 SOURCE docs/deploy/session-table.sql;

-- MySQL has no CREATE INDEX IF NOT EXISTS, so indexes are declared inline to keep the
-- script safe to re-run (spring.ai.session.repository.jdbc.initialize-schema=always).
CREATE TABLE IF NOT EXISTS AI_SESSION (
    -- Keys are case-sensitive, as on the other databases, not compared with the server's
    -- case-insensitive default collation. utf8mb4_bin still ignores trailing spaces.
    id            VARCHAR(255)  COLLATE utf8mb4_bin NOT NULL PRIMARY KEY,
    created_at    DATETIME(6)   NOT NULL,
    expires_at    DATETIME(6),
    metadata      LONGTEXT      NOT NULL,
    event_version BIGINT        NOT NULL DEFAULT 0,
    INDEX idx_ai_session_expires_at (expires_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

-- Indexed metadata attributes: one row per session and indexed attribute name (by
-- default the principal name). findByIndex(name, value) is one query over this table.
CREATE TABLE IF NOT EXISTS AI_SESSION_INDEX (
    session_id    VARCHAR(255)  COLLATE utf8mb4_bin NOT NULL,
    attr_name     VARCHAR(255)  COLLATE utf8mb4_bin NOT NULL,
    attr_value    VARCHAR(512)  COLLATE utf8mb4_bin NOT NULL,
    PRIMARY KEY (session_id, attr_name),
    INDEX idx_ai_session_index_name_value (attr_name, attr_value),
    CONSTRAINT fk_ai_session_index_session
        FOREIGN KEY (session_id) REFERENCES AI_SESSION (id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE IF NOT EXISTS AI_SESSION_EVENT (
    seq             BIGINT        NOT NULL AUTO_INCREMENT,
    id              VARCHAR(255)  COLLATE utf8mb4_bin NOT NULL PRIMARY KEY,
    session_id      VARCHAR(255)  COLLATE utf8mb4_bin NOT NULL,
    timestamp       DATETIME(6)   NOT NULL,
    -- Sized for EventType.MAX_NAME_LENGTH
    event_type      VARCHAR(64)   NOT NULL DEFAULT 'MESSAGE',
    -- NULL for an event that is not a message
    message_type    VARCHAR(20),
    message_content LONGTEXT,
    -- Message parts and metadata, or the payload of an event that is not a message
    payload         LONGTEXT      NOT NULL,
    synthetic       TINYINT(1)    NOT NULL DEFAULT 0,
    metadata        LONGTEXT      NOT NULL,
    UNIQUE KEY uq_ai_session_event_seq (seq),
    INDEX idx_ai_session_event_session_seq (session_id, seq),
    -- The newest compaction boundary of a session, on every read of the active view
    INDEX idx_ai_session_event_session_type_seq (session_id, event_type, seq),
    CONSTRAINT fk_ai_session_event_session
        FOREIGN KEY (session_id) REFERENCES AI_SESSION (id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;