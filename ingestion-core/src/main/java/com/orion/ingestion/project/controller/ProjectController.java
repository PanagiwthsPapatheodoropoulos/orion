package com.orion.ingestion.project.controller;

import com.orion.ingestion.audit.Auditable;
import com.orion.ingestion.connect.ConnectService;
import com.orion.ingestion.project.dto.CreateProjectRequest;
import com.orion.ingestion.project.dto.ProjectResponse;
import com.orion.ingestion.project.dto.UpdateProjectRequest;
import com.orion.ingestion.project.service.ProjectService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@Tag(name = "Projects", description = "Project registration, inspection, and telemetry scoping")
@RestController
@RequestMapping("/api/projects")
@RequiredArgsConstructor
public class ProjectController {

    private final ProjectService projectService;
    private final ConnectService connectService;

    @Operation(summary = "List all registered projects")
    @GetMapping
    public ResponseEntity<List<ProjectResponse>> getAllProjects() {
        return ResponseEntity.ok(projectService.getAllProjects());
    }

    @Operation(summary = "Get project details by ID")
    @GetMapping("/{id}")
    public ResponseEntity<ProjectResponse> getProjectById(@PathVariable Long id) {
        return ResponseEntity.ok(projectService.getProjectById(id));
    }

    @Operation(summary = "Register a new monitored project")
    @PostMapping
    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @Auditable
    public ResponseEntity<ProjectResponse> createProject(@Valid @RequestBody CreateProjectRequest req) {
        ProjectResponse created = projectService.createProject(req);
        return ResponseEntity.status(HttpStatus.CREATED).body(created);
    }

    @Operation(summary = "Update an existing project")
    @PutMapping("/{id}")
    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @Auditable
    public ResponseEntity<ProjectResponse> updateProject(
            @PathVariable Long id,
            @RequestBody UpdateProjectRequest req) {
        return ResponseEntity.ok(projectService.updateProject(id, req));
    }

    @Operation(summary = "Forget a project: removes its overlay, findings, incidents and topology nodes")
    @DeleteMapping("/{id}")
    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @Auditable
    public ResponseEntity<Map<String, Object>> deleteProject(@PathVariable Long id) {
        return ResponseEntity.ok(connectService.forgetProject(id));
    }
}
