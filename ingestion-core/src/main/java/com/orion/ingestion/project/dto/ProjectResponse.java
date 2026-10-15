package com.orion.ingestion.project.dto;

import com.orion.ingestion.project.enums.ProjectStatus;

import java.time.Instant;
import java.util.List;

public record ProjectResponse(
        Long id,
        String name,
        String displayName,
        String description,
        String repoPath,
        ProjectStatus status,
        List<String> services,
        Instant createdAt,
        Instant updatedAt
) {}
