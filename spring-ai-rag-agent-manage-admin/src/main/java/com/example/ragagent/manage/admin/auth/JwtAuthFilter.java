package com.example.ragagent.manage.admin.auth;

import java.io.IOException;
import java.util.List;
import java.util.Objects;

import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import com.example.ragagent.manage.admin.user.UserMapper;
import com.example.ragagent.manage.admin.user.entity.SysUser;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * JWT 鉴权过滤器。
 *
 * <p><b>安全审查修复（stale privilege / 非原子吊销）——鉴权以 DB 为准</b>：
 * 每请求按 uid 回查用户行，校验「存在 + 启用 + 令牌版本（token_epoch）匹配」，
 * 并以<b>库内当前角色</b>上权（不再信任 token 内 role claim）。因此：
 * <ul>
 *   <li>角色变更/降权即时生效——不存在"旧 ADMIN 令牌沿用至过期"的窗口</li>
 *   <li>重置密码/停用 在事务内自增 epoch——即使 Redis 吊销（kickAll）失败，
 *       旧令牌也会因版本不匹配立即失效（不再依赖 best-effort Redis 写）</li>
 *   <li>删除用户 → 行不存在 → 直接拒绝</li>
 * </ul>
 * @see com.example.ragagent.manage.admin.user.UserService 失效事件的 epoch 自增点</p>
 */
@Component
public class JwtAuthFilter extends OncePerRequestFilter {

    private final JwtService jwtService;
    private final TokenBlacklistService blacklistService;
    private final UserMapper userMapper;

    public JwtAuthFilter(JwtService jwtService, TokenBlacklistService blacklistService,
                         UserMapper userMapper) {
        this.jwtService = jwtService;
        this.blacklistService = blacklistService;
        this.userMapper = userMapper;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String header = request.getHeader("Authorization");
        if (header != null && header.startsWith("Bearer ")) {
            String token = header.substring(7);
            try {
                Claims claims = jwtService.parse(token);
                String jti = claims.getId();
                if (!blacklistService.isBlacklisted(jti)) {
                    Long uid = claims.get("uid", Long.class);
                    Long epochClaim = claims.get("epoch", Long.class);
                    SysUser user = uid == null ? null : userMapper.selectById(uid);
                    // DB 为准：存在 + 启用 + 令牌版本匹配（旧实现只信 token 内 role，
                    // 角色变更/重置密码后旧令牌仍有效——见类注释）
                    if (user != null
                            && user.getStatus() != null && user.getStatus() == 1
                            && Objects.equals(user.getTokenEpoch() == null ? 0L : user.getTokenEpoch(),
                                    epochClaim == null ? 0L : epochClaim)) {
                        var auth = new UsernamePasswordAuthenticationToken(
                                uid, jti, List.of(new SimpleGrantedAuthority("ROLE_" + user.getRole())));
                        SecurityContextHolder.getContext().setAuthentication(auth);
                    }
                }
            } catch (JwtException | IllegalArgumentException e) {
                // 无效/过期 token：不设置认证，由入口点返回 401
            }
        }
        chain.doFilter(request, response);
    }
}
