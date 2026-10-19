package com.orion.ingestion.auth.controller;

import com.orion.ingestion.auth.ClientIpResolver;
import com.orion.ingestion.auth.dto.LoginRequest;
import com.orion.ingestion.auth.dto.RegisterRequest;
import com.orion.ingestion.auth.entity.RefreshTokenEntity;
import com.orion.ingestion.auth.entity.UserEntity;
import com.orion.ingestion.auth.enums.UserRole;
import com.orion.ingestion.auth.repository.RefreshTokenRepository;
import com.orion.ingestion.auth.repository.UserRepository;
import com.orion.ingestion.auth.service.CookieService;
import com.orion.ingestion.auth.service.JwtService;
import com.orion.ingestion.auth.service.LoginRateLimiter;
import com.orion.ingestion.auth.service.TokenHasher;
import com.orion.ingestion.auth.LocalBypass;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.bind.annotation.*;

import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import com.orion.ingestion.auth.JwtAuthFilter;
import jakarta.annotation.PostConstruct;
import java.nio.charset.StandardCharsets;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import java.security.MessageDigest;
import java.util.Optional;
import java.util.UUID;

@Tag(name = "Authentication", description = "Endpoints for user authentication, token rotation, and active session inspection")
@RestController
@RequestMapping("/api/auth")
@RequiredArgsConstructor
public class AuthController {

    private final UserRepository userRepository;
    private final RefreshTokenRepository refreshTokenRepository;
    private final JwtService jwtService;
    private final CookieService cookieService;
    private final PasswordEncoder passwordEncoder;
    private final LoginRateLimiter loginRateLimiter;
    private final JdbcTemplate jdbc;
    private final LocalBypass localBypass;
    private final SecureRandom secureRandom = new SecureRandom();

    @Value("${orion.jwt.refresh-token-validity-ms:604800000}")
    private long refreshValidityMs;

    @Value("${orion.jwt.refresh-grace-seconds:10}")
    private long refreshGraceSeconds;

    private Instant refreshExpiry() {
        return Instant.now().plusMillis(refreshValidityMs);
    }

    @Value("${orion.auth.self-registration-enabled:false}")
    private boolean selfRegistrationEnabled;

    @Value("${orion.auth.bootstrap-token:}")
    private String bootstrapTokenConfigured;

    private final Environment env;

    /** The first account becomes ADMIN, so it needs proof: the bootstrap token, or the dev/test profile. Never "whoever calls first". */
    private boolean firstUserMayRegister(String presented) {
        if (!bootstrapTokenConfigured.isBlank()) {
            return presented != null && MessageDigest.isEqual(
                    bootstrapTokenConfigured.getBytes(StandardCharsets.UTF_8),
                    presented.getBytes(StandardCharsets.UTF_8));
        }
        return env.acceptsProfiles(Profiles.of("dev", "test"));
    }

    /** Same encoder and cost as real users, so "unknown user" and "wrong password" take equally long. */
    private String dummyHash;

    @PostConstruct
    void initDummyHash() {
        this.dummyHash = passwordEncoder.encode(UUID.randomUUID().toString());
        if (!bootstrapTokenConfigured.isBlank() && bootstrapTokenConfigured.length() < 24) {
            throw new IllegalStateException("ORION_BOOTSTRAP_TOKEN must be at least 24 characters");
        }
    }

    @Operation(summary = "Create a new user account (public self-registration with instant authentication)")
    @ApiResponse(responseCode = "201", description = "Account created and authenticated successfully")
    @ApiResponse(responseCode = "409", description = "Username already taken")
    @ApiResponse(responseCode = "422", description = "Validation error")
    @PostMapping("/register")
    @Transactional
    public ResponseEntity<?> register(
            @Valid @RequestBody RegisterRequest req,
            @RequestHeader(value = "X-Orion-Bootstrap-Token", required = false) String bootstrapToken,
            HttpServletResponse response) {
        // serialise sign-ups so two "first" accounts cannot both become ADMIN
        jdbc.queryForObject("SELECT pg_advisory_xact_lock(hashtext('orion:register'))", Object.class);
        boolean firstUser = userRepository.count() == 0;
        if (firstUser) {
            if (!firstUserMayRegister(bootstrapToken)) {
                return ResponseEntity.status(403).body(Map.of("error",
                        "No account exists yet and first-user registration is closed. Set ORION_ADMIN_PASSWORD_HASH, or ORION_BOOTSTRAP_TOKEN and send it as X-Orion-Bootstrap-Token."));
            }
        } else if (!selfRegistrationEnabled) {
            return ResponseEntity.status(403).body(Map.of("error", "Self-registration is disabled. Ask an administrator to create your account."));
        }
        if (userRepository.existsByUsernameIgnoreCase(req.username())) {
            return ResponseEntity.status(409).body(Map.of("error", "Username already taken"));
        }
        // First account ever becomes ADMIN (only after the check above), every self-registered account afterwards is read-only.
        UserRole assignedRole = firstUser ? UserRole.ROLE_ADMIN : UserRole.ROLE_VIEWER;
        var user = UserEntity.builder()
                .username(req.username())
                .passwordHash(passwordEncoder.encode(req.password()))
                .role(assignedRole)
                .build();
        userRepository.save(user);

        String accessToken = jwtService.generateAccessToken(user);
        String rawRefreshToken = generateSecureToken();

        RefreshTokenEntity tokenEntity = RefreshTokenEntity.builder()
                .user(user)
                .tokenHash(TokenHasher.sha256(rawRefreshToken))
                .expiresAt(refreshExpiry())
                .build();
        refreshTokenRepository.save(tokenEntity);

        String csrfToken = generateSecureToken();
        cookieService.setAuthCookies(response, accessToken, rawRefreshToken);
        cookieService.setCsrfCookie(response, csrfToken);

        return ResponseEntity.status(201).body(Map.of("username", user.getUsername(), "role", user.getRole().name()));
    }

    @Operation(summary = "Authenticate user and set secure HttpOnly JWT cookies")
    @ApiResponse(responseCode = "200", description = "Authentication successful")
    @ApiResponse(responseCode = "401", description = "Invalid credentials")
    @ApiResponse(responseCode = "429", description = "Too many failed attempts (locked out)")
    @PostMapping("/login")
    public ResponseEntity<?> login(@Valid @RequestBody LoginRequest req, HttpServletRequest httpRequest, HttpServletResponse response) {
        if (req.username() == null || req.username().isBlank() || req.password() == null) {
            return ResponseEntity.badRequest().body(Map.of("error", "username and password are required"));
        }
        String clientIp = ClientIpResolver.resolve(httpRequest);

        if (loginRateLimiter.isLocked(req.username(), clientIp)) {
            return ResponseEntity.status(429).body(Map.of("error", "Too many failed attempts. Try again later."));
        }

        var userOpt = userRepository.findByUsername(req.username());
        if (userOpt.isEmpty()) {
            loginRateLimiter.recordFailedAttempt(req.username(), clientIp);
            passwordEncoder.matches(req.password(), dummyHash);
            return ResponseEntity.status(401).body(Map.of("error", "Invalid credentials"));
        }

        UserEntity user = userOpt.get();
        if (!passwordEncoder.matches(req.password(), user.getPasswordHash())) {
            loginRateLimiter.recordFailedAttempt(req.username(), clientIp);
            return ResponseEntity.status(401).body(Map.of("error", "Invalid credentials"));
        }

        loginRateLimiter.resetOnSuccess(req.username(), clientIp);

        String accessToken = jwtService.generateAccessToken(user);
        String rawRefreshToken = generateSecureToken();

        RefreshTokenEntity tokenEntity = RefreshTokenEntity.builder()
                .user(user)
                .tokenHash(TokenHasher.sha256(rawRefreshToken))
                .expiresAt(refreshExpiry())
                .build();
        refreshTokenRepository.save(tokenEntity);

        String csrfToken = generateSecureToken();

        cookieService.setAuthCookies(response, accessToken, rawRefreshToken);
        cookieService.setCsrfCookie(response, csrfToken);

        return ResponseEntity.ok(Map.of("username", user.getUsername(), "role", user.getRole().name()));
    }

    @PostMapping("/refresh")
    @Transactional
    public ResponseEntity<?> refresh(HttpServletRequest request, HttpServletResponse response) {
        var refreshOpt = cookieService.extractCookie(request, CookieService.REFRESH_COOKIE_NAME);
        if (refreshOpt.isEmpty()) {
            return ResponseEntity.status(401).body(Map.of("error", "Refresh token missing"));
        }

        String presentedHash = TokenHasher.sha256(refreshOpt.get());
        var tokenEntityOpt = refreshTokenRepository.findByTokenHashWithUserForUpdate(presentedHash);
        if (tokenEntityOpt.isEmpty()) {
            cookieService.clearAuthCookies(response);
            return ResponseEntity.status(401).body(Map.of("error", "Invalid refresh token"));
        }

        RefreshTokenEntity oldToken = tokenEntityOpt.get();
        if (oldToken.isRevoked()) {
            // Two tabs refreshing at the same moment present the same cookie. The loser must not kill every session:
            // the browser already holds the successor cookie, so only a fresh access token is handed out.
            var successor = oldToken.getReplacedBy() == null ? Optional.<RefreshTokenEntity>empty()
                    : refreshTokenRepository.findByTokenHash(oldToken.getReplacedBy());
            boolean parallel = successor.isPresent() && !successor.get().isRevoked()
                    && successor.get().getCreatedAt().isAfter(Instant.now().minusSeconds(refreshGraceSeconds));
            if (parallel) {
                UserEntity u = oldToken.getUser();
                cookieService.setAccessCookie(response, jwtService.generateAccessToken(u));
                return ResponseEntity.ok(Map.of("status", "refreshed"));
            }
            refreshTokenRepository.revokeAllForUser(oldToken.getUser().getId());
            cookieService.clearAuthCookies(response);
            return ResponseEntity.status(401).body(Map.of("error", "Revoked refresh token reuse detected; all sessions terminated"));
        }

        if (oldToken.getExpiresAt().isBefore(Instant.now())) {
            oldToken.setRevoked(true);
            cookieService.clearAuthCookies(response);
            return ResponseEntity.status(401).body(Map.of("error", "Expired refresh token"));
        }

        UserEntity user = oldToken.getUser();
        String newRawRefreshToken = generateSecureToken();
        String newHash = TokenHasher.sha256(newRawRefreshToken);

        oldToken.setRevoked(true);
        oldToken.setReplacedBy(newHash);
        refreshTokenRepository.save(oldToken);

        RefreshTokenEntity newToken = RefreshTokenEntity.builder()
                .user(user)
                .tokenHash(newHash)
                .expiresAt(refreshExpiry())
                .build();
        refreshTokenRepository.save(newToken);

        String newAccessToken = jwtService.generateAccessToken(user);
        cookieService.setAuthCookies(response, newAccessToken, newRawRefreshToken);

        return ResponseEntity.ok(Map.of("status", "refreshed"));
    }

    @PostMapping("/logout")
    @Transactional
    public ResponseEntity<?> logout(HttpServletRequest request, HttpServletResponse response) {
        cookieService.extractCookie(request, CookieService.REFRESH_COOKIE_NAME).ifPresent(token -> {
            refreshTokenRepository.findByTokenHashWithUserForUpdate(TokenHasher.sha256(token)).ifPresent(entity -> {
                entity.setRevoked(true);
                refreshTokenRepository.save(entity);
            });
        });
        cookieService.clearAuthCookies(response);
        return ResponseEntity.ok(Map.of("status", "logged_out"));
    }

    @GetMapping("/me")
    public ResponseEntity<?> me(HttpServletRequest request, HttpServletResponse response) {
        var tokenOpt = cookieService.extractCookie(request, CookieService.ACCESS_COOKIE_NAME);
        if (tokenOpt.isEmpty()) {
            ResponseEntity<?> local = localAdmin(request, response);
            if (local != null) return local;
            return ResponseEntity.status(401).body(Map.of("error", "Not authenticated"));
        }
        try {
            var claims = jwtService.validateAndExtractClaims(tokenOpt.get());
            if (jwtService.isRevoked(claims)) {
                cookieService.clearAuthCookies(response);
                return ResponseEntity.status(401).body(Map.of("error", "Session was closed"));
            }
            if (cookieService.extractCookie(request, CookieService.CSRF_COOKIE_NAME).isEmpty()) {
                cookieService.setCsrfCookie(response, generateSecureToken());   // self-heal: without it every POST gets 403
            }
            // the DB is the authority (same rule as JwtAuthFilter): a demoted or deleted user must not keep a stale role
            var current = userRepository.findByUsername(claims.getSubject());
            if (current.isEmpty()) {
                cookieService.clearAuthCookies(response);
                return ResponseEntity.status(401).body(Map.of("error", "Account no longer exists"));
            }
            if (JwtAuthFilter.claimedVersion(claims) != current.get().getTokenVersion()) {
                cookieService.clearAuthCookies(response);
                return ResponseEntity.status(401).body(Map.of("error", "Session was closed"));
            }
            return ResponseEntity.ok(Map.of("username", current.get().getUsername(), "role", current.get().getRole().name()));
        } catch (Exception e) {
            ResponseEntity<?> local = localAdmin(request, response);
            if (local != null) return local;
            return ResponseEntity.status(401).body(Map.of("error", "Invalid or expired session"));
        }
    }

    /** Dev bypass: answer /me as the local admin and make sure the CSRF cookie exists. */
    private ResponseEntity<?> localAdmin(HttpServletRequest request, HttpServletResponse response) {
        if (!localBypass.allows(request)) return null;
        if (cookieService.extractCookie(request, CookieService.CSRF_COOKIE_NAME).isEmpty()) {
            cookieService.setCsrfCookie(response, generateSecureToken());
        }
        return ResponseEntity.ok(Map.of("username", LocalBypass.USER, "role", "ROLE_ADMIN", "bypass", true));
    }

    private String generateSecureToken() {
        byte[] randomBytes = new byte[32];
        secureRandom.nextBytes(randomBytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(randomBytes);
    }
}
