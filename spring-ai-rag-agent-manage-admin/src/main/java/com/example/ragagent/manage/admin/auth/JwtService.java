package com.example.ragagent.manage.admin.auth;

import java.time.Duration;
import java.util.Date;
import java.util.UUID;

import javax.crypto.SecretKey;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;

@Component
public class JwtService {

    private final SecretKey key;
    private final Duration ttl;

    public JwtService(
            @Value("${app.auth.jwt-secret}") String secret,
            @Value("${app.auth.token-ttl}") Duration ttl) {
        this.key = Keys.hmacShaKeyFor(secret.getBytes());
        this.ttl = ttl;
    }

    public String generate(Long uid, String role) {
        return generate(uid, role, 0L);
    }

    /**
     * 签发令牌（安全审查修复：携带 token_epoch 版本号）。
     * JwtAuthFilter 每请求比对库内当前 epoch——角色变更/重置密码/停用后
     * 旧令牌立即失效，不依赖 Redis 吊销是否成功。
     */
    public String generate(Long uid, String role, long tokenEpoch) {
        return generateForTest(uid, role, ttl, tokenEpoch);
    }

    /** 供测试构造过期 token；生产路径只走 generate 的带 epoch 版本。 */
    public String generateForTest(Long uid, String role, Duration ttlOverride) {
        return generateForTest(uid, role, ttlOverride, 0L);
    }

    public String generateForTest(Long uid, String role, Duration ttlOverride, long tokenEpoch) {
        Date now = new Date();
        return Jwts.builder()
                .id(UUID.randomUUID().toString())
                .claim("uid", uid)
                .claim("role", role)
                .claim("epoch", tokenEpoch)
                .issuedAt(now)
                .expiration(new Date(now.getTime() + ttlOverride.toMillis()))
                .signWith(key)
                .compact();
    }

    public Claims parse(String token) {
        return Jwts.parser()
                .verifyWith(key)
                .build()
                .parseSignedClaims(token)
                .getPayload();
    }

    public String jti(Claims claims) {
        return claims.getId();
    }

    public long ttlSeconds() {
        return ttl.toSeconds();
    }
}
