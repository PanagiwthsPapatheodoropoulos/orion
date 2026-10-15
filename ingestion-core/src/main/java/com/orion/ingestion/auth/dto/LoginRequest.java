package com.orion.ingestion.auth.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;

public record LoginRequest(
        @NotBlank(message = "Username cannot be blank")
        @Schema(description = "Account username", example = "alice")
        String username,

        @NotBlank(message = "Password cannot be blank")
        @Schema(description = "Account password", example = "SecretPass2026!")
        String password
) {}
