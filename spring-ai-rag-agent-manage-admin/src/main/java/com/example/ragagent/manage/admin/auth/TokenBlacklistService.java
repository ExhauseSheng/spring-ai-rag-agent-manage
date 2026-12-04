package com.example.ragagent.manage.admin.auth;

import java.time.Duration;
import java.util.Set;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

@Service
public class TokenBlacklistService {

    private static final String BLACKLIST_KEY = "auth:blacklist:jti:";
    private static final String USER_TOKENS_KEY = "auth:user_tokens:";

    private final StringRedisTemplate redis;
    private final JwtService jwtService;

    public TokenBlacklistService(StringRedisTemplate redis, JwtService jwtService) {
        this.redis = redis;
        this.jwtService = jwtService;
    }

    public void blacklist(String jti, Duration ttl) {
        redis.opsForValue().set(BLACKLIST_KEY + jti, "1", ttl);
    }

    public boolean isBlacklisted(String jti) {
        return Boolean.TRUE.equals(redis.hasKey(BLACKLIST_KEY + jti));
    }

    public void registerToken(Long uid, String jti) {
        redis.opsForSet().add(USER_TOKENS_KEY + uid, jti);
    }

    /** 停用/删除用户时踢掉其全部在线 token。 */
    public void kickAll(Long uid) {
        String key = USER_TOKENS_KEY + uid;
        Set<String> jtiSet = redis.opsForSet().members(key);
        if (jtiSet != null) {
            Duration ttl = Duration.ofSeconds(jwtService.ttlSeconds());
            for (String jti : jtiSet) {
                blacklist(jti, ttl);
            }
        }
        redis.delete(key);
    }
}
