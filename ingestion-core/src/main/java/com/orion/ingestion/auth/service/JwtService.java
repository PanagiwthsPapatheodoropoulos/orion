package com.orion.ingestion.auth.service;

import com.orion.ingestion.auth.entity.UserEntity;
import com.orion.ingestion.auth.enums.UserRole;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.util.Date;
import org.springframework.data.redis.core.StringRedisTemplate;
import java.time.Duration;
import java.util.Locale;

@Service
public class JwtService {

    private static final String REVOKED_PREFIX = "auth:revoked-before:";

    private final SecretKey key;
    private final long accessTokenValidityMs;
    private final StringRedisTemplate redis;

    public JwtService(@Value("${orion.jwt.secret}") String secret,
                      @Value("${orion.jwt.access-token-validity-ms:900000}") long validityMs,
                      StringRedisTemplate redis) {
        this.key = Keys.hmacShaKeyFor(secret.getBytes(StandardCharsets.UTF_8));
        this.accessTokenValidityMs = validityMs;
        this.redis = redis;
    }

    /** Every access token issued before this second stops working (password change / reset). */
    public void revokeAccessTokens(String username) {
        try {
            redis.opsForValue().set(REVOKED_PREFIX + String.valueOf(username).toLowerCase(Locale.ROOT),
                    String.valueOf(System.currentTimeMillis() / 1000),
                    Duration.ofMillis(accessTokenValidityMs + 60_000));
        } catch (Exception ignored) {
            // refresh tokens are already revoked; the access token dies on its own within its validity
        }
    }

    public boolean isRevoked(Claims claims) {
        try {
            String v = redis.opsForValue().get(REVOKED_PREFIX + String.valueOf(claims.getSubject()).toLowerCase(Locale.ROOT));
            return v != null && claims.getIssuedAt() != null && claims.getIssuedAt().getTime() / 1000 <= Long.parseLong(v);
        } catch (Exception e) {
            // Redis unreachable: the tokenVersion check in SessionValidator (DB) still catches password changes and role changes
            return false;
        }
    }

    /** True while Redis answers. SessionValidator may bridge a Postgres outage with signed claims only while this holds. */
    public boolean revocationStoreReachable() {
        try {
            redis.hasKey(REVOKED_PREFIX + "__probe__");
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    public String generateAccessToken(UserEntity user) {
        return generateAccessToken(user.getUsername(),
                user.getRole() != null ? user.getRole().name() : UserRole.ROLE_VIEWER.name(), user.getTokenVersion());
    }

    public String generateAccessToken(String username, String role, int tokenVersion) {
        return Jwts.builder()
                .subject(username)
                .claim("role", role)
                .claim("tv", tokenVersion)
                .issuedAt(new Date())
                .expiration(new Date(System.currentTimeMillis() + accessTokenValidityMs))
                .signWith(key)
                .compact();
    }

    public Claims validateAndExtractClaims(String token) {
        return Jwts.parser()
                .verifyWith(key)
                .build()
                .parseSignedClaims(token)
                .getPayload();
    }
}
