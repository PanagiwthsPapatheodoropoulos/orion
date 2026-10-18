package com.orion.ingestion.auth;

import com.orion.ingestion.auth.entity.UserEntity;
import com.orion.ingestion.auth.enums.UserRole;
import com.orion.ingestion.auth.repository.UserRepository;
import com.orion.ingestion.auth.service.JwtService;
import io.jsonwebtoken.Claims;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SessionValidatorTest {

    private final JwtService jwt = mock(JwtService.class);
    private final UserRepository users = mock(UserRepository.class);
    private final Claims claims = mock(Claims.class);

    private SessionValidator validator(UserEntity user, int tokenVersion, boolean revoked) {
        when(jwt.validateAndExtractClaims("tok")).thenReturn(claims);
        when(claims.getSubject()).thenReturn("alice");
        when(claims.get("tv", Integer.class)).thenReturn(tokenVersion);
        when(jwt.isRevoked(claims)).thenReturn(revoked);
        when(users.findByUsername("alice")).thenReturn(Optional.ofNullable(user));
        return new SessionValidator(jwt, users);
    }

    private static UserEntity user(UserRole role, int version) {
        return UserEntity.builder().username("alice").passwordHash("x").role(role).tokenVersion(version).build();
    }

    @Test
    void validTokenYieldsTheDatabaseRole() {
        var s = validator(user(UserRole.ROLE_OPERATOR, 3), 3, false).validate("tok");
        assertThat(s).isPresent();
        assertThat(s.get().role()).isEqualTo("ROLE_OPERATOR");
    }

    @Test
    void staleTokenVersionIsRejected() {   // role change / password reset bumped it
        assertThat(validator(user(UserRole.ROLE_ADMIN, 4), 3, false).validate("tok")).isEmpty();
    }

    @Test
    void deletedUserIsRejected() {
        assertThat(validator(null, 0, false).validate("tok")).isEmpty();
    }

    @Test
    void revokedTokenIsRejected() {
        assertThat(validator(user(UserRole.ROLE_VIEWER, 0), 0, true).validate("tok")).isEmpty();
    }

    @Test
    void bothStoresDownFailsClosed() {
        when(jwt.validateAndExtractClaims("tok")).thenReturn(claims);
        when(claims.getSubject()).thenReturn("alice");
        when(jwt.isRevoked(claims)).thenReturn(false);
        when(users.findByUsername("alice")).thenThrow(new RuntimeException("db down"));
        when(jwt.revocationStoreReachable()).thenReturn(false);
        assertThat(new SessionValidator(jwt, users).validate("tok")).isEmpty();
    }

    @Test
    void garbageTokenIsRejected() {
        when(jwt.validateAndExtractClaims(eq("bad"))).thenThrow(new IllegalArgumentException("bad"));
        assertThat(new SessionValidator(jwt, users).validate("bad")).isEmpty();
        assertThat(new SessionValidator(jwt, users).validate(null)).isEmpty();
    }
}
