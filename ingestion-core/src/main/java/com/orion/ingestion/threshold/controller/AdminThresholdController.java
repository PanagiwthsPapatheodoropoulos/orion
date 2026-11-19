package com.orion.ingestion.threshold.controller;

import com.orion.ingestion.audit.Auditable;
import com.orion.ingestion.config.ServiceThresholds;
import com.orion.ingestion.threshold.service.ThresholdConfigService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

@Tag(name = "Admin Thresholds", description = "Service-level anomaly detection threshold management")
@RestController
@RequestMapping("/api/admin/thresholds")
@RequiredArgsConstructor
public class AdminThresholdController {

    private final ThresholdConfigService thresholdService;

    @Operation(summary = "List every configured threshold (including __default__)")
    @GetMapping
    public ResponseEntity<Map<String, ServiceThresholds>> all() {
        return ResponseEntity.ok(thresholdService.all());
    }

    @Operation(summary = "Remove a per-service override (falls back to the default)")
    @DeleteMapping("/{service}")
    @PreAuthorize("hasRole('ADMIN')")
    @Auditable
    public ResponseEntity<Void> remove(@PathVariable String service) {
        thresholdService.removeThresholds(service);
        return ResponseEntity.noContent().build();
    }

    @Operation(summary = "Get anomaly detection thresholds for a specific service")
    @GetMapping("/{service}")
    public ResponseEntity<ServiceThresholds> getThresholds(
            @Parameter(description = "Service identifier (or __default__)", example = "checkout-api")
            @PathVariable String service) {
        return ResponseEntity.ok(thresholdService.getThresholds(service));
    }

    @Operation(summary = "Update anomaly detection thresholds for a service (Admin only)")
    @PutMapping("/{service}")
    @PreAuthorize("hasRole('ADMIN')")
    @Auditable
    public ResponseEntity<ServiceThresholds> updateThresholds(
            @PathVariable String service,
            @Valid @RequestBody ServiceThresholds req) {
        if (!service.matches("[A-Za-z0-9_.:-]{1,100}")) {
            throw new IllegalArgumentException("service name may only contain letters, digits and _ . : - (max 100 chars)");
        }
        thresholdService.updateThresholds(service, req);
        return ResponseEntity.ok(thresholdService.getThresholds(service));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<?> badRequest(IllegalArgumentException e) {
        return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
    }
}
