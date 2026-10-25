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
import com.orion.ingestion.connect.ConnectProperties;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.info.BuildProperties;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import java.util.LinkedHashMap;

@Tag(name = "Configuration", description = "Client bootstrap runtime configuration")
@RestController
@RequestMapping("/api/config")
@RequiredArgsConstructor
public class ConfigController {

    private final UserRepository users;
    private final ConnectProperties connect;
    private final ObjectProvider<BuildProperties> build;

    @Value("${orion.ui.app-name:ORION Command Center}") private String appName;
    @Value("${orion.version:5.2.0}") private String version;
    @Value("${orion.auth.self-registration-enabled:false}") private boolean selfRegistration;
    @Value("${orion.telemetry-studio.enabled:true}") private boolean telemetryStudio;
    @Value("${orion.auth.bootstrap-token:}") private String bootstrapToken;
    private final Environment env;

    @Operation(summary = "Fetch application runtime configuration and WebSocket endpoints")
    @GetMapping
    public ResponseEntity<Map<String, Object>> getRuntimeConfig() {
        boolean firstRun = false;
        boolean bootstrapRequired = false;
        try {
            boolean empty = users.count() == 0;
            bootstrapRequired = empty && !bootstrapToken.isBlank();   // the UI asks for the token
            firstRun = empty && bootstrapToken.isBlank()
                    && env.acceptsProfiles(Profiles.of("dev", "test"));
        } catch (Exception ignored) { }
        Map<String, Object> cfg = new LinkedHashMap<>();
        cfg.put("appName", appName);
        cfg.put("version", build.getIfAvailable() != null ? build.getIfAvailable().getVersion() : version);
        cfg.put("selfRegistration", selfRegistration);
        cfg.put("telemetryStudio", telemetryStudio);
        cfg.put("firstRun", firstRun);
        cfg.put("bootstrapRequired", bootstrapRequired);
        cfg.put("wsEndpoint", "/ws/incidents");
        cfg.put("apiBase", "/api");
        cfg.put("otlpHttpPort", connect.collectorPort());   // what a developer points an app's OTLP exporter at
        cfg.put("otlpGrpcPort", connect.collectorGrpcPort());
        return ResponseEntity.ok(cfg);
    }
}
