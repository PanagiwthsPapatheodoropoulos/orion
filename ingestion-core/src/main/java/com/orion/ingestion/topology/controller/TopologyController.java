package com.orion.ingestion.topology.controller;

import com.orion.ingestion.topology.service.TopologyGraphService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import com.orion.ingestion.connect.DependencyGraphEngine;
import com.orion.ingestion.connect.UniversalRouteScanner;
import com.orion.ingestion.project.service.ProjectService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.*;

@Tag(name = "Topology", description = "Live service mesh topology and inter-service telemetry graphs")
@RestController
@RequestMapping("/api/topology")
@RequiredArgsConstructor
public class TopologyController {

    private final TopologyGraphService topologyService;
    private final DependencyGraphEngine dependencyEngine;
    private final UniversalRouteScanner routeScanner;
    private final ProjectService projectService;

    @Operation(summary = "Retrieve active service dependency graph with call rates, errors, and p99 latencies")
    @ApiResponse(responseCode = "200", description = "Live topology graph retrieved")
    @GetMapping
    public ResponseEntity<Map<String, Object>> getTopology() {
        Map<String, Object> live = topologyService.getLiveTopology();
        Set<String> allowed = projectService.allowedServicesForCurrentUser();
        if (allowed == null) return ResponseEntity.ok(live);

        Map<String, Object> scoped = new LinkedHashMap<>(live);
        if (live.get("nodes") instanceof Collection<?> nodes) {
            scoped.put("nodes", nodes.stream().map(String::valueOf).filter(allowed::contains).toList());
        }
        if (live.get("edges") instanceof Collection<?> edges) {
            scoped.put("edges", edges.stream()
                    .filter(e -> e instanceof Map<?, ?> m
                            && allowed.contains(String.valueOf(m.get("source")))
                            && allowed.contains(String.valueOf(m.get("target"))))
                    .toList());
        }
        if (live.get("serviceStats") instanceof Map<?, ?> stats) {
            Map<Object, Object> filteredStats = new LinkedHashMap<>();
            stats.forEach((k, v) -> {
                if (allowed.contains(String.valueOf(k))) filteredStats.put(k, v);
            });
            scoped.put("serviceStats", filteredStats);
        }
        return ResponseEntity.ok(scoped);
    }

    @Operation(summary = "Service dependency graph: compose files, env URLs, ports and live telemetry, plus a type per service")
    @GetMapping("/dependencies")
    public ResponseEntity<DependencyGraphEngine.Graph> getDependencies(@RequestParam(required = false) String project) {
        if (project != null && !project.isBlank()) {
            projectService.getProjectByName(project);
        } else if (projectService.allowedServicesForCurrentUser() != null) {
            return ResponseEntity.ok(new DependencyGraphEngine.Graph(Map.of(), Map.of()));
        }
        return ResponseEntity.ok(dependencyEngine.build(project));
    }

    @Operation(summary = "Inbound HTTP routes per service: OpenAPI, source code, proxy configs and live traffic (feeds the Telemetry Studio)")
    @GetMapping("/routes")
    public ResponseEntity<Map<String, List<UniversalRouteScanner.RouteEntry>>> getRoutes(@RequestParam(required = false) String project) {
        if (project != null && !project.isBlank()) {
            projectService.getProjectByName(project);
        } else if (projectService.allowedServicesForCurrentUser() != null) {
            return ResponseEntity.ok(Map.of());
        }
        return ResponseEntity.ok(routeScanner.routes(project));
    }
}
