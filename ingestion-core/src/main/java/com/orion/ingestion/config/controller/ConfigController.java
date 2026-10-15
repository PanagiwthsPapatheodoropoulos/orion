package com.orion.ingestion.config.controller;

import com.orion.ingestion.auth.repository.UserRepository;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@Tag(name = "Configuration", description = "Client bootstrap runtime configuration")
@RestController
@RequestMapping("/api/config")
@RequiredArgsConstructor
public class ConfigController {

    private final UserRepository users;
    private final org.springframework.beans.factory.ObjectProvider<org.springframework.boot.info.BuildProperties> build;

    @Value("${orion.ui.app-name:ORION Command Center}") private String appName;
    @Value("${orion.version:5.2.0}") private String version;
    @Value("${orion.auth.self-registration-enabled:false}") private boolean selfRegistration;
    @Value("${orion.telemetry-studio.enabled:true}") private boolean telemetryStudio;

    @Operation(summary = "Fetch application runtime configuration and WebSocket endpoints")
    @GetMapping
    public ResponseEntity<Map<String, Object>> getRuntimeConfig() {
        boolean firstRun = false;
        try { firstRun = users.count() == 0; } catch (Exception ignored) { }
        return ResponseEntity.ok(Map.of(
                "appName", appName,
                "version", build.getIfAvailable() != null ? build.getIfAvailable().getVersion() : version,
                "selfRegistration", selfRegistration,
                "telemetryStudio", telemetryStudio,
                "firstRun", firstRun,
                "wsEndpoint", "/ws/incidents",
                "apiBase", "/api"));
    }
}
