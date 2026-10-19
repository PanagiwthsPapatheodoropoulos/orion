package com.orion.ingestion.auth.service;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Failed-login limiter. Redis is the shared truth; while Redis is unreachable the SAME limits are enforced from a
 * per-replica in-memory cache (so brute force stays throttled) and logins keep working instead of returning HTTP 500.
 */
@Slf4j
@Service
public class LoginRateLimiter {

    private static final String ATTEMPTS_PREFIX = "login:attempts:";
    private static final String USER_PREFIX = "login:user-attempts:";

    private final StringRedisTemplate redis;
    private final Counter lockoutCounter;
    private final Counter degradedCounter;
    private final int maxAttempts;
    private final long lockoutWindowSeconds;
    private final Cache<String, AtomicInteger> local;
    private final AtomicLong lastDegradedLog = new AtomicLong();

    public LoginRateLimiter(StringRedisTemplate redis, MeterRegistry meterRegistry,
                            @Value("${orion.login.max-attempts:5}") int maxAttempts,
                            @Value("${orion.login.lockout-window-seconds:900}") long lockoutWindowSeconds) {
        this.redis = redis;
        this.maxAttempts = maxAttempts;
        this.lockoutWindowSeconds = lockoutWindowSeconds;
        this.local = Caffeine.newBuilder().expireAfterWrite(Duration.ofSeconds(lockoutWindowSeconds)).maximumSize(50_000).build();
        this.lockoutCounter = Counter.builder("orion_login_lockouts_total")
                .description("Number of login attempts rejected due to rate limiting")
                .register(meterRegistry);
        this.degradedCounter = Counter.builder("orion_login_ratelimiter_degraded_total")
                .description("Rate-limiter calls served from the in-memory fallback because Redis was unreachable")
                .register(meterRegistry);
    }

    private static String norm(String username) {
        String u = username == null ? "" : username.trim().toLowerCase();
        return u.length() > 64 ? u.substring(0, 64) : u;
    }

    public boolean isLocked(String username, String clientIp) {
        String u = norm(username);
        String ipKey = ATTEMPTS_PREFIX + u + ":" + clientIp;
        String userKey = USER_PREFIX + u;
        boolean locked;
        try {
            locked = isOver(ipKey, maxAttempts) || isOver(userKey, maxAttempts * 4);   // per-account cap across all IPs
        } catch (RuntimeException e) {
            degraded(e);
            locked = localCount(ipKey) >= maxAttempts || localCount(userKey) >= maxAttempts * 4;
        }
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
        String ipKey = ATTEMPTS_PREFIX + u + ":" + clientIp;
        String userKey = USER_PREFIX + u;
        try {
            bump(ipKey);
            bump(userKey);
        } catch (RuntimeException e) {
            degraded(e);
            local.get(ipKey, k -> new AtomicInteger()).incrementAndGet();
            local.get(userKey, k -> new AtomicInteger()).incrementAndGet();
        }
    }

    private void bump(String key) {
        Long n = redis.opsForValue().increment(key);
        // also repair a counter that lost its TTL (crash between INCR and EXPIRE would lock the user out for ever)
        Long ttl = n != null && n > 1L ? redis.getExpire(key) : null;
        if (n != null && (n == 1L || (ttl != null && ttl < 0))) redis.expire(key, Duration.ofSeconds(lockoutWindowSeconds));
    }

    public void resetOnSuccess(String username, String clientIp) {
        String u = norm(username);
        String ipKey = ATTEMPTS_PREFIX + u + ":" + clientIp;
        String userKey = USER_PREFIX + u;
        local.invalidate(ipKey);
        local.invalidate(userKey);
        try {
            redis.delete(ipKey);
            redis.delete(userKey);
        } catch (RuntimeException e) {
            degraded(e);   // a successful login must never turn into HTTP 500 because the counters could not be cleared
        }
    }

    private int localCount(String key) {
        AtomicInteger c = local.getIfPresent(key);
        return c == null ? 0 : c.get();
    }

    private void degraded(RuntimeException e) {
        degradedCounter.increment();
        long now = System.currentTimeMillis();
        long last = lastDegradedLog.get();
        if (now - last > 30_000 && lastDegradedLog.compareAndSet(last, now)) {
            log.warn("Redis is unavailable for the login rate limiter: using the per-replica in-memory fallback: {}", e.getMessage());
        }
    }
}
