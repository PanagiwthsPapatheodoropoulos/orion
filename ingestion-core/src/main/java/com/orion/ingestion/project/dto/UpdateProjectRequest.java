package com.orion.ingestion.project.dto;

import com.orion.ingestion.project.enums.ProjectStatus;

import java.util.List;

public record UpdateProjectRequest(
        String displayName,
        String description,
        String repoPath,
        ProjectStatus status,
        List<String> services
) {}
