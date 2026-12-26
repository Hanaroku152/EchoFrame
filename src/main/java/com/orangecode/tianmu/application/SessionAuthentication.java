package com.orangecode.tianmu.application;

import com.orangecode.tianmu.utils.JwtUtil;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;
import java.util.List;

/** Shared JWT and online-session rule for HTTP and WebSocket ingress. */
@Component
public class SessionAuthentication {
    // Login may replace the session after the interceptor has authenticated this request.
    private static final DefaultRedisScript<Long> LOGOUT = new DefaultRedisScript<>("""
            if redis.call('get', KEYS[1]) == ARGV[1] then
                return redis.call('del', KEYS[1])
            end
            return 0
            """, Long.class);
    private final StringRedisTemplate redis;
    public SessionAuthentication(StringRedisTemplate redis) { this.redis = redis; }

    private static String token(String authorization) {
        return authorization != null && authorization.startsWith("Bearer ")
                ? authorization.substring(7) : authorization;
    }

    public boolean logout(long userId, String authorization) {
        String token = token(authorization);
        return token != null && !token.isBlank()
                && Long.valueOf(1).equals(redis.execute(LOGOUT, List.of(Long.toString(userId)), token));
    }

    public Long authenticate(String authorization) {
        String token = token(authorization);
        if (token == null || token.isBlank() || token.length() > 8192) return null;
        try {
            var claims = JwtUtil.parse(token);
            if (claims == null || claims.getSubject() == null || !claims.getSubject().matches("[1-9][0-9]{0,18}")) return null;
            long userId = Long.parseLong(claims.getSubject());
            return token.equals(redis.opsForValue().get(claims.getSubject())) ? userId : null;
        } catch (IllegalArgumentException invalidTokenOrSubject) { return null; }
    }
}
