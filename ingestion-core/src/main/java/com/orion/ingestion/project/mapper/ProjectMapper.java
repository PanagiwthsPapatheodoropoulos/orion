package com.orion.ingestion.project.mapper;

import com.orion.ingestion.project.dto.ProjectResponse;
import com.orion.ingestion.project.entity.ProjectEntity;
import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

@Component
public class ProjectMapper {

    public ProjectResponse toResponse(ProjectEntity entity) {
        if (entity == null) return null;

        List<String> serviceList = Collections.emptyList();
        if (entity.getServices() != null && !entity.getServices().isBlank()) {
            serviceList = Arrays.stream(entity.getServices().split(","))
                    .map(String::trim)
                    .filter(s -> !s.isEmpty())
                    .toList();
        }

        return new ProjectResponse(
                entity.getId(),
                entity.getName(),
                entity.getDisplayName() != null ? entity.getDisplayName() : entity.getName(),
                entity.getDescription(),
                entity.getRepoPath(),
                entity.getStatus(),
                serviceList,
                entity.getCreatedAt(),
                entity.getUpdatedAt()
        );
    }
}
