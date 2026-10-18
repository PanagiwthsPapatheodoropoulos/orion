package com.orion.ingestion.auth.entity;

import com.orion.ingestion.auth.enums.UserRole;
import jakarta.persistence.*;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;

@Entity
@Table(name = "users")
@Getter
@Setter
@Builder
@AllArgsConstructor
@NoArgsConstructor
public class UserEntity {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, unique = true, length = 50)
    private String username;

    @Column(nullable = false, length = 255)
    private String passwordHash;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    @Builder.Default
    private UserRole role = UserRole.ROLE_VIEWER;

    @Column(nullable = false)
    @Builder.Default
    private Instant createdAt = Instant.now();

    /** Bumped on password change / reset: every access token carrying an older value is dead. */
    @Column(name = "token_version", nullable = false)
    @Builder.Default
    private int tokenVersion = 0;
}
