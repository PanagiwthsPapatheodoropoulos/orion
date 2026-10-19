package com.orion.ingestion.auth.controller;

import com.orion.ingestion.audit.Auditable;
import com.orion.ingestion.auth.ClientIpResolver;
import com.orion.ingestion.auth.repository.RefreshTokenRepository;
import com.orion.ingestion.auth.repository.UserRepository;
import com.orion.ingestion.auth.service.CookieService;
import com.orion.ingestion.auth.service.LoginRateLimiter;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.security.Principal;
import java.util.Map;
import com.orion.ingestion.auth.service.JwtService;

@Tag(name = "Account", description = "Self-service account actions for the signed-in user")
@RestController
@RequestMapping("/api/account")
@RequiredArgsConstructor
public class AccountController {

    private final UserRepository users;
    private final RefreshTokenRepository refreshTokens;
    private final PasswordEncoder encoder;
    private final CookieService cookies;
    private final LoginRateLimiter limiter;
    private final JwtService jwt;

    public record ChangePasswordRequest(
            @NotBlank(message = "Current password is required") String currentPassword,
            @NotBlank @Size(min = 12, max = 72, message = "Password must be 12-72 characters (bcrypt limit)") String newPassword) {}

    /** Changes the password, closes every session of the user (all devices) and signs this browser out. */
    @PostMapping("/password")
    @Transactional
    @Auditable
    public ResponseEntity<?> changePassword(@Valid @RequestBody ChangePasswordRequest req, Principal principal,
                                            HttpServletRequest request, HttpServletResponse response) {
        String username = principal.getName();
        String ip = ClientIpResolver.resolve(request);
        if (limiter.isLocked(username, ip)) {
            return ResponseEntity.status(429).body(Map.of("error", "Too many failed attempts. Try again later."));
        }
        var user = users.findByUsername(username).orElse(null);
        if (user == null || !encoder.matches(req.currentPassword(), user.getPasswordHash())) {
            limiter.recordFailedAttempt(username, ip);
            return ResponseEntity.status(403).body(Map.of("error", "Current password is incorrect"));
        }
        limiter.resetOnSuccess(username, ip);
        user.setPasswordHash(encoder.encode(req.newPassword()));
        user.setTokenVersion(user.getTokenVersion() + 1);
        users.save(user);
        refreshTokens.revokeAllForUser(user.getId());
        jwt.revokeAccessTokens(username);
        cookies.clearAuthCookies(response);
        return ResponseEntity.ok(Map.of("status", "password_changed", "reauthenticate", true));
    }
}
