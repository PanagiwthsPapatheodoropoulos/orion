package com.orion.ingestion.auth;

import com.orion.ingestion.auth.entity.UserEntity;
import com.orion.ingestion.auth.enums.UserRole;
import com.orion.ingestion.auth.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

@Slf4j
@Component
@RequiredArgsConstructor
public class AdminBootstrapRunner implements ApplicationRunner {

    private final UserRepository users;
    private final PasswordEncoder encoder;

    @Value("${orion.bootstrap.admin.username:admin}") private String username;
    @Value("${orion.bootstrap.admin.password:}") private String password;
    @Value("${orion.bootstrap.admin.password-hash:}") private String passwordHash;

    @Override
    public void run(ApplicationArguments args) {
        if (password.isBlank() && passwordHash.isBlank()) {
            log.warn("Admin bootstrap skipped (no ORION_ADMIN_PASSWORD / ORION_ADMIN_PASSWORD_HASH set). {} user(s) exist. "
                    + "Outside dev the first account can only be created with ORION_BOOTSTRAP_TOKEN.", users.count());
            return;
        }
        if (users.findByUsername(username).isPresent()) return;
        if (passwordHash.isBlank() && password.length() < 12) {
            throw new IllegalStateException("ORION_ADMIN_PASSWORD must be at least 12 characters.");
        }
        UserEntity admin = new UserEntity();
        admin.setUsername(username);
        admin.setPasswordHash(passwordHash.isBlank() ? encoder.encode(password) : passwordHash);
        admin.setRole(UserRole.ROLE_ADMIN);
        try {
            users.save(admin);
            log.info("Bootstrap admin user '{}' created.", username);
        } catch (DataIntegrityViolationException raced) {
            log.info("Admin user already created by another replica.");
        }
    }
}
