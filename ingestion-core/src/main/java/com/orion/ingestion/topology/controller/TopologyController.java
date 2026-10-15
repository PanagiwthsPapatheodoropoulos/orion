package com.orion.ingestion.topology.controller;

import com.orion.ingestion.topology.service.TopologyGraphService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

@Tag(name = "Topology", description = "Live service mesh topology and inter-service telemetry graphs")
@RestController
@RequestMapping("/api/topology")
@RequiredArgsConstructor
public class TopologyController {

    private final TopologyGraphService topologyService;

    @Operation(summary = "Retrieve active service dependency graph with call rates, errors, and p99 latencies")
    @ApiResponse(responseCode = "200", description = "Live topology graph retrieved")
    @GetMapping
    public ResponseEntity<Map<String, Object>> getTopology() {
        return ResponseEntity.ok(topologyService.getLiveTopology());
    }

    @Operation(summary = "HTTP routes seen on real server spans, grouped by service (feeds the Telemetry Studio dropdowns)")
    @GetMapping("/routes")
    public ResponseEntity<Map<String, List<String>>> getRoutes() {
        return ResponseEntity.ok(topologyService.getKnownRoutes());
    }
}
