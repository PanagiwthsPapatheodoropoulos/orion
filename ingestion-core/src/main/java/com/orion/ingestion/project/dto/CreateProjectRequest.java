package com.orion.ingestion.project.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.util.List;

public record CreateProjectRequest(
        @NotBlank(message = "Project identifier name is required")
        @Size(min = 2, max = 100, message = "Name must be 2-100 characters")
        @Pattern(regexp = "^[a-zA-Z0-9_.\\-]+$", message = "Name may only contain letters, numbers, _, ., -")
        String name,

        String displayName,
        String description,
        String repoPath,
        List<String> services
) {}
