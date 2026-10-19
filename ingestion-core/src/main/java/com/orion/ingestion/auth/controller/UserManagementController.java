package com.orion.ingestion.auth.controller;

import com.orion.ingestion.auth.entity.UserEntity;
import com.orion.ingestion.auth.repository.UserRepository;
import com.orion.ingestion.auth.dto.CreateUserRequest;
import com.orion.ingestion.auth.dto.UserSummary;
import com.orion.ingestion.auth.enums.UserRole;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.bind.annotation.*;

import java.util.Map;
import com.orion.ingestion.audit.Auditable;
import com.orion.ingestion.auth.repository.RefreshTokenRepository;
import com.orion.ingestion.auth.service.JwtService;
import org.springframework.transaction.annotation.Transactional;
import java.security.Principal;

/**
 * Admin-only user management: list users, create accounts, change roles, deactivate.
 * All endpoints require ROLE_ADMIN. Passwords are always BCrypt-hashed before persistence.
 */
@Tag(name = "User Management", description = "Admin-only endpoint for provisioning and managing ORION user accounts")
@RestController
@RequestMapping("/api/admin/users")
@RequiredArgsConstructor
@PreAuthorize("hasRole('ADMIN')")
public class UserManagementController {

    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;
    private final RefreshTokenRepository refreshTokenRepository;
    private final JwtService jwtService;

    @Operation(summary = "List all user accounts")
    @ApiResponse(responseCode = "200", description = "User list")
    @GetMapping
    public ResponseEntity<?> listUsers() {
        var users = userRepository.findAll().stream()
                .map(UserSummary::from)
                .toList();
        return ResponseEntity.ok(users);
    }

    @Operation(summary = "Create a new user account", description = "Roles: ROLE_ADMIN, ROLE_OPERATOR, ROLE_VIEWER")
    @ApiResponse(responseCode = "201", description = "User created")
    @ApiResponse(responseCode = "409", description = "Username already exists")
    @ApiResponse(responseCode = "422", description = "Invalid role")
    @PostMapping
    @Auditable
    public ResponseEntity<?> createUser(@Valid @RequestBody CreateUserRequest req) {
        if (userRepository.existsByUsernameIgnoreCase(req.username())) {
            return ResponseEntity.status(409)
                    .body(Map.of("error", "Username already exists"));
        }
        var user = UserEntity.builder()
                .username(req.username())
                .passwordHash(passwordEncoder.encode(req.password()))
                .role(req.role())
                .build();
        userRepository.save(user);
        return ResponseEntity.status(201).body(UserSummary.from(user));
    }

    @Operation(summary = "Update user role")
    @ApiResponse(responseCode = "200", description = "Role updated")
    @ApiResponse(responseCode = "404", description = "User not found")
    @PatchMapping("/{id}/role")
    @Transactional
    @Auditable
    public ResponseEntity<?> updateRole(
            @PathVariable Long id,
            @RequestBody Map<String, String> body) {
        String roleStr = body.get("role");
        if (roleStr == null || roleStr.isBlank()) {
            return ResponseEntity.unprocessableEntity().body(Map.of("error", "role is required"));
        }
        UserRole newRole;
        try {
            newRole = UserRole.fromString(roleStr);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.unprocessableEntity()
                    .body(Map.of("error", "Invalid role: " + roleStr));
        }

        var userOpt = userRepository.findById(id);
        if (userOpt.isEmpty()) {
            return ResponseEntity.status(404).body(Map.of("error", "User not found"));
        }
        var user = userOpt.get();
        if (user.getRole() == UserRole.ROLE_ADMIN && newRole != UserRole.ROLE_ADMIN
                && userRepository.countByRole(UserRole.ROLE_ADMIN) <= 1) {
            return ResponseEntity.status(409).body(Map.of("error", "Cannot demote the last administrator"));
        }
        user.setRole(newRole);
        user.setTokenVersion(user.getTokenVersion() + 1);      // every old access token (and WebSocket) dies; the next refresh carries the new role
        userRepository.save(user);
        jwtService.revokeAccessTokens(user.getUsername());     // Redis marker: all replicas reject the old tokens immediately
        return ResponseEntity.ok(UserSummary.from(user));
    }

    @Operation(summary = "Reset a user's password and sign them out everywhere")
    @ApiResponse(responseCode = "200", description = "Password reset")
    @ApiResponse(responseCode = "404", description = "User not found")
    @ApiResponse(responseCode = "422", description = "Invalid password")
    @PutMapping("/{id}/password")
    @Transactional
    @Auditable
    public ResponseEntity<?> resetPassword(@PathVariable Long id, @RequestBody Map<String, String> body) {
        String pw = body.get("password");
        if (pw == null || pw.length() < 12 || pw.length() > 72) {
            return ResponseEntity.unprocessableEntity().body(Map.of("error", "Password must be 12-72 characters (bcrypt limit)"));
        }
        var user = userRepository.findById(id).orElse(null);
        if (user == null) return ResponseEntity.status(404).body(Map.of("error", "User not found"));
        user.setPasswordHash(passwordEncoder.encode(pw));
        user.setTokenVersion(user.getTokenVersion() + 1);
        userRepository.save(user);
        refreshTokenRepository.revokeAllForUser(id);
        jwtService.revokeAccessTokens(user.getUsername());
        return ResponseEntity.ok(Map.of("status", "password_reset"));
    }

    @Operation(summary = "Delete / deactivate a user account")
    @ApiResponse(responseCode = "204", description = "User deleted")
    @ApiResponse(responseCode = "404", description = "User not found")
    @DeleteMapping("/{id}")
    @Transactional
    @Auditable
    public ResponseEntity<?> deleteUser(@PathVariable Long id, Principal principal) {
        var target = userRepository.findById(id);
        if (target.isEmpty()) {
            return ResponseEntity.status(404).body(Map.of("error", "User not found"));
        }
        if (principal != null && principal.getName().equals(target.get().getUsername())) {
            return ResponseEntity.status(409).body(Map.of("error", "You cannot delete your own account"));
        }
        if (target.get().getRole() == UserRole.ROLE_ADMIN && userRepository.countByRole(UserRole.ROLE_ADMIN) <= 1) {
            return ResponseEntity.status(409).body(Map.of("error", "Cannot delete the last administrator"));
        }
        jwtService.revokeAccessTokens(target.get().getUsername());   // sessions and sockets of a deleted user stop working at once
        refreshTokenRepository.revokeAllForUser(id);
        userRepository.deleteById(id);
        return ResponseEntity.noContent().build();
    }
}
