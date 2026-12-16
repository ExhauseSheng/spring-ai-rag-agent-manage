package com.example.ragagent.manage.admin.knowledge;

import java.util.List;

import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.example.ragagent.manage.admin.knowledge.entity.KnowledgeBase;

/**
 * 知识库可见范围单一来源（M5-T2）。
 *
 * <p>唯一规则：管理员看全部；普通用户只看
 * {@code id IN (SELECT kb_id FROM kb_authorization WHERE user_id = uid)}。
 * <b>不包含 created_by 分支</b>：建库接口仅 ADMIN 可用，created_by 永远是管理员 id，
 * 普通用户没有创建路径；加进去会引入"被降权管理员重见自建库"的新语义。
 * {@code KnowledgeBaseService.list()/page()} 与 dashboard 统计都从这里取，禁止复制第二份。</p>
 *
 * <p>raw SQL 使用 {@link #visibleKbIdsSql(Scope)} + {@link #visibleKbIdsArgs(Scope)}（uid 为
 * JDBC 绑定参数）；MP Wrapper 使用 {@link #applyTo(LambdaQueryWrapper, Scope)}（uid 来自
 * 认证主体的 Long，经 {@link #currentUid()} 强制转型，不存在请求字符串拼入路径）。</p>
 */
public final class KbVisibilityPolicy {

    private KbVisibilityPolicy() {
    }

    /** 当前请求的可见范围快照（admin / uid）。 */
    public record Scope(boolean admin, Long uid) {
    }

    /** 从认证上下文取当前范围（dashboard 用）。 */
    public static Scope current() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null) {
            return new Scope(false, null);
        }
        boolean admin = auth.getAuthorities().stream()
                .anyMatch(a -> "ROLE_ADMIN".equals(a.getAuthority()));
        return new Scope(admin, currentUid());
    }

    /** 兼容 list/page 的显式 isAdmin 入参；普通用户从认证上下文补 uid。 */
    public static Scope scopeFor(boolean isAdmin) {
        return isAdmin ? new Scope(true, null) : new Scope(false, currentUid());
    }

    /** 可见知识库 ID 子查询（raw SQL，uid 用 ? 绑定）。 */
    public static String visibleKbIdsSql(Scope scope) {
        if (scope.admin()) {
            return "SELECT id FROM knowledge_base";
        }
        return "SELECT kb_id FROM kb_authorization WHERE user_id = ?";
    }

    /** 与 {@link #visibleKbIdsSql(Scope)} 的 ? 占位符一一对应；uid 为空时返回永不命中的哨兵。 */
    public static List<Object> visibleKbIdsArgs(Scope scope) {
        if (scope.admin()) {
            return List.of();
        }
        Long uid = scope.uid();
        // 防御：认证主体异常时不得退化成"全量可见"
        return uid == null ? List.of(-1L) : List.of(uid);
    }

    /** 将同一规则应用到 MP LambdaQueryWrapper（list/page 复用）。 */
    public static void applyTo(LambdaQueryWrapper<KnowledgeBase> qw, Scope scope) {
        if (scope.admin()) {
            return;
        }
        Long uid = scope.uid();
        if (uid == null) {
            qw.apply("1 = 0");
            return;
        }
        qw.inSql(KnowledgeBase::getId,
                "SELECT kb_id FROM kb_authorization WHERE user_id = " + uid);
    }

    /** 认证主体必须为 Long（JwtAuthFilter 注入 uid）；非 Long 直接转型失败，绝不拼入 SQL。 */
    public static Long currentUid() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        return auth == null ? null : (Long) auth.getPrincipal();
    }
}