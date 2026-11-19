package com.orion.ingestion.topology.controller;

import com.orion.ingestion.topology.service.TopologyGraphService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import com.orion.ingestion.connect.DependencyGraphEngine;
import com.orion.ingestion.connect.UniversalRouteScanner;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

@Tag(name = "Topology", description = "Live service mesh topology and inter-service telemetry graphs")
@RestController
@RequestMapping("/api/topology")
@RequiredArgsConstructor
public class TopologyController {

    private final TopologyGraphService topologyService;
    private final DependencyGraphEngine dependencyEngine;
    private final UniversalRouteScanner routeScanner;

    @Operation(summary = "Retrieve active service dependency graph with call rates, errors, and p99 latencies")
    @ApiResponse(responseCode = "200", description = "Live topology graph retrieved")
    @GetMapping
    public ResponseEntity<Map<String, Object>> getTopology() {
        return ResponseEntity.ok(topologyService.getLiveTopology());
    }

    @Operation(summary = "Service dependency graph: compose files, env URLs, ports and live telemetry, plus a type per service")
    @GetMapping("/dependencies")
    public ResponseEntity<DependencyGraphEngine.Graph> getDependencies(@RequestParam(required = false) String project) {
        return ResponseEntity.ok(dependencyEngine.build(project));
    }

    @Operation(summary = "Inbound HTTP routes per service: OpenAPI, source code, proxy configs and live traffic (feeds the Telemetry Studio)")
    @GetMapping("/routes")
    public ResponseEntity<Map<String, List<UniversalRouteScanner.RouteEntry>>> getRoutes(@RequestParam(required = false) String project) {
        return ResponseEntity.ok(routeScanner.routes(project));
    }
}
