package com.orion.ingestion.auth.enums;

import com.fasterxml.jackson.annotation.JsonCreator;

public enum UserRole {
    ROLE_ADMIN,
    ROLE_OPERATOR,
    ROLE_VIEWER;

    @JsonCreator
    public static UserRole fromString(String value) {
        if (value == null || value.isBlank()) {
            return ROLE_VIEWER;
        }
        String clean = value.trim().toUpperCase();
        if (!clean.startsWith("ROLE_")) {
            clean = "ROLE_" + clean;
        }
        for (UserRole role : values()) {
            if (role.name().equalsIgnoreCase(clean)) {
                return role;
            }
        }
        throw new IllegalArgumentException("Invalid user role: " + value);
    }
}
