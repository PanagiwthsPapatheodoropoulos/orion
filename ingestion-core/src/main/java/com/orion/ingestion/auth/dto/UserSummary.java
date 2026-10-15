package com.orion.ingestion.auth.dto;

import com.orion.ingestion.auth.entity.UserEntity;

public record UserSummary(Long id, String username, String role, String createdAt) {
    public static UserSummary from(UserEntity e) {
        return new UserSummary(
                e.getId(),
                e.getUsername(),
                e.getRole() != null ? e.getRole().name() : "",
                e.getCreatedAt() != null ? e.getCreatedAt().toString() : ""
        );
    }
}
