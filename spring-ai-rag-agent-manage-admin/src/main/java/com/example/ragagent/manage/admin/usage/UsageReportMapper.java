package com.example.ragagent.manage.admin.usage;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/**
 * 用量报表只读查询（A1）。**只加查询，不动 qa_usage 写入路径。**
 *
 * <p>口径（三条 SQL 共用同一 WHERE）：
 * 金额 {@code SUM(cost_usd)}、token 各项 {@code SUM(prompt_tokens/completion_tokens/cache_read_tokens)}、
 * 时间按 {@code created_at}（{@code >= from 00:00}，{@code < to+1 天 00:00}）、
 * {@code partial=1} 只计入 {@code interrupted_count}，其 token/花费仍计入所有 SUM。</p>
 *
 * <p>刻意不 SUM {@code total_tokens}：它 = prompt+completion，历史行可能不一致，再 SUM 一次
 * 必然与两项之和对不上。也不展示 {@code cache_write_tokens}：当前厂商（DeepSeek）无此计费项、恒 0；
 * 换 Anthropic 类接口（有 cache write）时需要补列并加价。</p>
 *
 * <p>数据量过 10 万行时增加 {@code (created_at)} 索引（V15，需审批）；当前量级小，允许全扫。</p>
 */
@Mapper
public interface UsageReportMapper {

    @Select("""
            <script>
            SELECT COUNT(*) AS qa_count,
                   COALESCE(SUM(prompt_tokens), 0) AS prompt_tokens,
                   COALESCE(SUM(completion_tokens), 0) AS completion_tokens,
                   COALESCE(SUM(cache_read_tokens), 0) AS cache_hit_tokens,
                   COALESCE(SUM(cost_usd), 0) AS cost_usd,
                   COALESCE(AVG(latency_ms), 0) AS avg_latency_ms,
                   COALESCE(SUM(partial), 0) AS interrupted_count
            FROM qa_usage
            WHERE created_at &gt;= #{from} AND created_at &lt; #{toExclusive}
            <if test="kbId != null"> AND kb_id = #{kbId}</if>
            <if test="userId != null"> AND user_id = #{userId}</if>
            </script>
            """)
    Map<String, Object> totals(@Param("from") LocalDateTime from,
                               @Param("toExclusive") LocalDateTime toExclusive,
                               @Param("kbId") Long kbId,
                               @Param("userId") Long userId);

    @Select("""
            <script>
            SELECT DATE_FORMAT(created_at, '%Y-%m-%d') AS grp_key,
                   DATE_FORMAT(created_at, '%Y-%m-%d') AS grp_label,
                   COUNT(*) AS qa_count,
                   COALESCE(SUM(prompt_tokens), 0) AS prompt_tokens,
                   COALESCE(SUM(completion_tokens), 0) AS completion_tokens,
                   COALESCE(SUM(cache_read_tokens), 0) AS cache_hit_tokens,
                   COALESCE(SUM(cost_usd), 0) AS cost_usd,
                   COALESCE(SUM(latency_ms), 0) AS latency_ms_sum,
                   COALESCE(SUM(partial), 0) AS interrupted_count
            FROM qa_usage
            WHERE created_at &gt;= #{from} AND created_at &lt; #{toExclusive}
            <if test="kbId != null"> AND kb_id = #{kbId}</if>
            <if test="userId != null"> AND user_id = #{userId}</if>
            GROUP BY DATE_FORMAT(created_at, '%Y-%m-%d')
            ORDER BY grp_key ASC
            </script>
            """)
    List<Map<String, Object>> byDay(@Param("from") LocalDateTime from,
                                    @Param("toExclusive") LocalDateTime toExclusive,
                                    @Param("kbId") Long kbId,
                                    @Param("userId") Long userId);

    @Select("""
            <script>
            SELECT CAST(q.kb_id AS CHAR) AS grp_key,
                   COALESCE(kb.name, '已删除知识库') AS grp_label,
                   COUNT(*) AS qa_count,
                   COALESCE(SUM(q.prompt_tokens), 0) AS prompt_tokens,
                   COALESCE(SUM(q.completion_tokens), 0) AS completion_tokens,
                   COALESCE(SUM(q.cache_read_tokens), 0) AS cache_hit_tokens,
                   COALESCE(SUM(q.cost_usd), 0) AS cost_usd,
                   COALESCE(SUM(q.latency_ms), 0) AS latency_ms_sum,
                   COALESCE(SUM(q.partial), 0) AS interrupted_count
            FROM qa_usage q
            LEFT JOIN knowledge_base kb ON kb.id = q.kb_id
            WHERE q.created_at &gt;= #{from} AND q.created_at &lt; #{toExclusive}
            <if test="kbId != null"> AND q.kb_id = #{kbId}</if>
            <if test="userId != null"> AND q.user_id = #{userId}</if>
            GROUP BY q.kb_id, kb.name
            ORDER BY cost_usd DESC, grp_key ASC
            </script>
            """)
    List<Map<String, Object>> byKb(@Param("from") LocalDateTime from,
                                   @Param("toExclusive") LocalDateTime toExclusive,
                                   @Param("kbId") Long kbId,
                                   @Param("userId") Long userId);

    /**
     * 按用户分组。{@code user_id} 允许 NULL（V7），**必须保留为独立 {@code key="unknown"}**，
     * 不许 COALESCE 进某个真实用户；其花费仍计入 totals（否则合计≠分组和）。
     */
    @Select("""
            <script>
            SELECT CASE WHEN q.user_id IS NULL THEN 'unknown' ELSE CAST(q.user_id AS CHAR) END AS grp_key,
                   CASE WHEN q.user_id IS NULL THEN '未知用户（无归属）'
                        ELSE COALESCE(NULLIF(u.nickname, ''), u.username, '已删除用户') END AS grp_label,
                   COUNT(*) AS qa_count,
                   COALESCE(SUM(q.prompt_tokens), 0) AS prompt_tokens,
                   COALESCE(SUM(q.completion_tokens), 0) AS completion_tokens,
                   COALESCE(SUM(q.cache_read_tokens), 0) AS cache_hit_tokens,
                   COALESCE(SUM(q.cost_usd), 0) AS cost_usd,
                   COALESCE(SUM(q.latency_ms), 0) AS latency_ms_sum,
                   COALESCE(SUM(q.partial), 0) AS interrupted_count
            FROM qa_usage q
            LEFT JOIN sys_user u ON u.id = q.user_id
            WHERE q.created_at &gt;= #{from} AND q.created_at &lt; #{toExclusive}
            <if test="kbId != null"> AND q.kb_id = #{kbId}</if>
            <if test="userId != null"> AND q.user_id = #{userId}</if>
            GROUP BY q.user_id, u.nickname, u.username
            ORDER BY cost_usd DESC, grp_key ASC
            </script>
            """)
    List<Map<String, Object>> byUser(@Param("from") LocalDateTime from,
                                     @Param("toExclusive") LocalDateTime toExclusive,
                                     @Param("kbId") Long kbId,
                                     @Param("userId") Long userId);
}