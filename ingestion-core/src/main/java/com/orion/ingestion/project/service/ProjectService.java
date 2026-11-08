package com.orion.ingestion.project.service;

import com.orion.ingestion.project.dto.CreateProjectRequest;
import com.orion.ingestion.project.dto.ProjectResponse;
import com.orion.ingestion.project.dto.UpdateProjectRequest;
import com.orion.ingestion.project.entity.ProjectEntity;
import com.orion.ingestion.project.enums.ProjectStatus;
import com.orion.ingestion.project.mapper.ProjectMapper;
import com.orion.ingestion.project.repository.ProjectRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Slf4j
@Service
@RequiredArgsConstructor
public class ProjectService {

    private final ProjectRepository projectRepository;
    private final ProjectMapper projectMapper;
    private final StringRedisTemplate redis;

    /** Tells every open browser (and the IDE extension) that the project list changed. Sent AFTER the commit, so a refetch sees the new row. */
    private void announce() {
        Runnable send = () -> {
            try {
                redis.convertAndSend("orion:events:projects", "{\"type\":\"PROJECTS_EVENT\"}");
            } catch (Exception ignored) {
                // best effort: the browser re-syncs when it reconnects
            }
        };
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(
                    new TransactionSynchronization() {
                        @Override public void afterCommit() { send.run(); }
                    });
        } else {
            send.run();
        }
    }

    @Transactional(readOnly = true)
    public List<ProjectResponse> getAllProjects() {
        return projectRepository.findAll().stream()
                .map(projectMapper::toResponse)
                .toList();
    }

    @Transactional(readOnly = true)
    public ProjectResponse getProjectById(Long id) {
        return projectRepository.findById(id)
                .map(projectMapper::toResponse)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Project not found with id: " + id));
    }

    @Transactional(readOnly = true)
    public ProjectResponse getProjectByName(String name) {
        return projectRepository.findByName(name)
                .map(projectMapper::toResponse)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Project not found with name: " + name));
    }

    @Transactional
    public ProjectResponse createProject(CreateProjectRequest req) {
        if (projectRepository.existsByName(req.name())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Project already exists with name: " + req.name());
        }

        String servicesStr = req.services() != null ? String.join(",", req.services()) : "";

        ProjectEntity entity = ProjectEntity.builder()
                .name(req.name())
                .displayName(req.displayName() != null ? req.displayName() : req.name())
                .description(req.description())
                .repoPath(req.repoPath())
                .status(ProjectStatus.ACTIVE)
                .services(servicesStr)
                .build();

        ProjectEntity saved = projectRepository.save(entity);
        announce();
        log.info("Registered new project '{}' (id: {}) with {} services", saved.getName(), saved.getId(),
                req.services() != null ? req.services().size() : 0);
        return projectMapper.toResponse(saved);
    }

    @Transactional
    public ProjectResponse updateProject(Long id, UpdateProjectRequest req) {
        ProjectEntity entity = projectRepository.findById(id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Project not found with id: " + id));

        if (req.displayName() != null) entity.setDisplayName(req.displayName());
        if (req.description() != null) entity.setDescription(req.description());
        if (req.repoPath() != null) entity.setRepoPath(req.repoPath());
        if (req.status() != null) entity.setStatus(req.status());
        if (req.services() != null) entity.setServices(String.join(",", req.services()));

        ProjectEntity updated = projectRepository.save(entity);
        announce();
        return projectMapper.toResponse(updated);
    }

    @Transactional
    public void deleteProject(Long id) {
        if (!projectRepository.existsById(id)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Project not found with id: " + id);
        }
        projectRepository.deleteById(id);
        log.info("Deleted project id: {}", id);
        announce();
    }
}
