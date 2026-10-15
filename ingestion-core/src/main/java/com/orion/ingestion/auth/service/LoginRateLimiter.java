package com.orion.ingestion.auth.service;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;

@Slf4j
@Service
public class LoginRateLimiter {

    private final StringRedisTemplate redis;
    private final Counter lockoutCounter;

    @Value("${orion.login.max-attempts:5}")
    private int maxAttempts;

    @Value("${orion.login.lockout-window-seconds:900}")
    private long lockoutWindowSeconds;

    private static final String ATTEMPTS_PREFIX = "login:attempts:";

    public LoginRateLimiter(StringRedisTemplate redis, MeterRegistry meterRegistry) {
        this.redis = redis;
        this.lockoutCounter = Counter.builder("orion_login_lockouts_total")
                .description("Number of login attempts rejected due to rate limiting")
                .register(meterRegistry);
    }

    private static final String USER_PREFIX = "login:user-attempts:";

    private static String norm(String username) {
        String u = username == null ? "" : username.trim().toLowerCase();
        return u.length() > 64 ? u.substring(0, 64) : u;
    }

    public boolean isLocked(String username, String clientIp) {
        String u = norm(username);
        boolean locked = isOver(ATTEMPTS_PREFIX + u + ":" + clientIp, maxAttempts)
                || isOver(USER_PREFIX + u, maxAttempts * 4);   // per-account cap across all IPs
        if (locked) {
            lockoutCounter.increment();
            log.warn("Login blocked due to rate limit: user={} ip={}", u, clientIp);
        }
        return locked;
    }

    private boolean isOver(String key, int limit) {
        String v = redis.opsForValue().get(key);
        if (v == null) return false;
        try { return Integer.parseInt(v) >= limit; } catch (NumberFormatException e) { return false; }
    }

    public void recordFailedAttempt(String username, String clientIp) {
        String u = norm(username);
        bump(ATTEMPTS_PREFIX + u + ":" + clientIp);
        bump(USER_PREFIX + u);
    }

    private void bump(String key) {
        Long n = redis.opsForValue().increment(key);
        // also repair a counter that lost its TTL (crash between INCR and EXPIRE would lock the user out for ever)
        Long ttl = n != null && n > 1L ? redis.getExpire(key) : null;
        if (n != null && (n == 1L || (ttl != null && ttl < 0))) redis.expire(key, Duration.ofSeconds(lockoutWindowSeconds));
    }

    public void resetOnSuccess(String username, String clientIp) {
        String u = norm(username);
        redis.delete(ATTEMPTS_PREFIX + u + ":" + clientIp);
        redis.delete(USER_PREFIX + u);
    }
}
