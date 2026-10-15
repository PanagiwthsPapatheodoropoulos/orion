package com.orion.ingestion.auth.dto;

import com.orion.ingestion.auth.enums.UserRole;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

public record CreateUserRequest(
        @NotBlank(message = "Username is required")
        @Size(min = 3, max = 50, message = "Username must be 3-50 characters")
        @Pattern(regexp = "^[a-zA-Z0-9_.-]+$", message = "Username may only contain letters, digits, _, ., -")
        String username,

        @NotBlank(message = "Password is required")
        @Size(min = 12, max = 72, message = "Password must be 12-72 characters (bcrypt limit)")
        String password,

        @NotNull(message = "Role is required")
        UserRole role
) {}
