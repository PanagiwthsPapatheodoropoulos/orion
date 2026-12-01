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

import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Slf4j
@Service
@RequiredArgsConstructor
public class ProjectService {

    private final ProjectRepository projectRepository;
    private final ProjectMapper projectMapper;
    private final StringRedisTemplate redis;

    private static String currentUsername() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        return auth != null && auth.isAuthenticated() ? auth.getName() : null;
    }

    private static boolean isAdmin() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !auth.isAuthenticated()) return true; // internal / non-HTTP context
        return auth.getAuthorities().stream().anyMatch(a -> "ROLE_ADMIN".equals(a.getAuthority()));
    }

    private static void assertCanAccess(ProjectEntity entity) {
        if (isAdmin()) return;
        String user = currentUsername();
        if (user == null || !Objects.equals(entity.getOwnerUsername(), user)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Access denied to project: " + entity.getName());
        }
    }

    /** Returns null when unrestricted (admin), or the project and service names owned by the current user. */
    @Transactional(readOnly = true)
    public Set<String> allowedServicesForCurrentUser() {
        if (isAdmin()) return null;
        String user = currentUsername();
        return user == null ? Set.of() : allowedServicesFor(user);
    }

    /** Project names count too: config and dependency findings are filed under the project name. */
    @Transactional(readOnly = true)
    public Set<String> allowedServicesFor(String username) {
        Set<String> out = new HashSet<>();
        for (ProjectEntity p : projectRepository.findByOwnerUsername(username)) {
            out.add(p.getName());
            if (p.getServices() == null) continue;
            for (String s : p.getServices().split(",")) {
                String t = s.trim();
                if (!t.isEmpty()) out.add(t);
            }
        }
        return out;
    }

    /** A non-admin may not claim a project/service name that another owner already uses (that would grant their findings). */
    private void assertNotClaimedByOthers(String ownName, Collection<String> services) {
        if (isAdmin()) return;
        Set<String> wanted = new HashSet<>();
        if (ownName != null) wanted.add(ownName.trim().toLowerCase(Locale.ROOT));
        if (services != null) services.forEach(s -> { if (s != null && !s.isBlank()) wanted.add(s.trim().toLowerCase(Locale.ROOT)); });
        String me = currentUsername();
        for (ProjectEntity p : projectRepository.findAll()) {
            if (Objects.equals(p.getOwnerUsername(), me)) continue;
            Set<String> taken = new HashSet<>();
            taken.add(p.getName().toLowerCase(Locale.ROOT));
            if (p.getServices() != null) {
                for (String s : p.getServices().split(",")) if (!s.isBlank()) taken.add(s.trim().toLowerCase(Locale.ROOT));
            }
            for (String w : wanted) {
                if (taken.contains(w)) {
                    throw new ResponseStatusException(HttpStatus.CONFLICT, "A project or service named '" + w + "' is already registered");
                }
            }
        }
    }

    /** repoPath lets ORION read the mounted workspace: only an admin may point a project at a folder. */
    private static void requireAdminForRepoPath(String repoPath) {
        if (!isAdmin() && repoPath != null && !repoPath.isBlank()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Only an administrator can link a project to a workspace folder");
        }
    }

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
        List<ProjectEntity> rows = isAdmin()
                ? projectRepository.findAll()
                : projectRepository.findByOwnerUsername(currentUsername());
        return rows.stream()
                .map(projectMapper::toResponse)
                .toList();
    }

    @Transactional(readOnly = true)
    public ProjectResponse getProjectById(Long id) {
        ProjectEntity entity = projectRepository.findById(id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Project not found with id: " + id));
        assertCanAccess(entity);
        return projectMapper.toResponse(entity);
    }

    @Transactional(readOnly = true)
    public ProjectResponse getProjectByName(String name) {
        ProjectEntity entity = projectRepository.findByName(name)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Project not found with name: " + name));
        assertCanAccess(entity);
        return projectMapper.toResponse(entity);
    }

    @Transactional
    public ProjectResponse createProject(CreateProjectRequest req) {
        requireAdminForRepoPath(req.repoPath());
        assertNotClaimedByOthers(req.name(), req.services());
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
                .ownerUsername(currentUsername())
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
        assertCanAccess(entity);
        requireAdminForRepoPath(req.repoPath());
        if (req.services() != null) assertNotClaimedByOthers(entity.getName(), req.services());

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
        ProjectEntity entity = projectRepository.findById(id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Project not found with id: " + id));
        assertCanAccess(entity);
        projectRepository.deleteById(id);
        log.info("Deleted project id: {}", id);
        announce();
    }
}
