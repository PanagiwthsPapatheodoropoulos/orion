package com.orion.ingestion.auth;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.orion.ingestion.auth.repository.UserRepository;
import com.orion.ingestion.auth.service.JwtService;
import io.jsonwebtoken.Claims;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Optional;

/** ONE definition of "this access token is still good": signature, expiry, revocation, user exists, tokenVersion, DB role. */
@Component
public class SessionValidator {

    public record Session(String username, String role) {}
    private record Current(String role, int tokenVersion) {}

    private final JwtService jwt;
    private final UserRepository users;
    private final Cache<String, Current> current = Caffeine.newBuilder()
            .expireAfterWrite(Duration.ofSeconds(5)).maximumSize(2000).build();

    public SessionValidator(JwtService jwt, UserRepository users) {
        this.jwt = jwt;
        this.users = users;
    }

    public Optional<Session> validate(String token) {
        if (token == null || token.isBlank()) return Optional.empty();
        try {
            Claims claims = jwt.validateAndExtractClaims(token);
            String username = claims.getSubject();
            if (username == null || username.isBlank() || jwt.isRevoked(claims)) return Optional.empty();
            Current cur = currentOf(username, claims);
            if (cur.role().isEmpty() || cur.tokenVersion() != JwtAuthFilter.claimedVersion(claims)) return Optional.empty();
            return Optional.of(new Session(username, cur.role()));
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    /** The DB is the authority for role and token version. Role "" = user no longer exists. */
    private Current currentOf(String username, Claims claims) {
        try {
            return current.get(username, u -> users.findByUsername(u)
                    .map(x -> new Current(x.getRole().name(), x.getTokenVersion())).orElse(new Current("", 0)));
        } catch (Exception e) {
            // Postgres is down. The signed claims may stand in ONLY while Redis can still answer the revocation check
            // (role and password changes write a revoked-before marker there). With both stores down nothing can
            // confirm the token, so fail closed: validate() turns this exception into "no session".
            if (!jwt.revocationStoreReachable()) throw new IllegalStateException("auth stores unavailable: failing closed", e);
            String r = claims.get("role", String.class);
            return new Current(r == null ? "" : r, JwtAuthFilter.claimedVersion(claims));
        }
    }
}
